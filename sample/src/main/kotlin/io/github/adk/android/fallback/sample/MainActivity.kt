package io.github.adk.android.fallback.sample

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView
import io.github.adk.android.fallback.api.AllBackendsFailedException
import io.github.adk.android.fallback.api.BackendUnavailableException
import io.github.adk.android.fallback.api.ChatMessage
import io.github.adk.android.fallback.api.ChunkSignal
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelClient
import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.api.ModelLoadException
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.api.Role
import io.github.adk.android.fallback.config.CloudProtocol
import io.github.adk.android.fallback.config.resilientModelClient
import io.github.adk.android.fallback.spi.Availability
import io.github.adk.android.fallback.spi.AvailabilityProbe
import io.github.adk.android.fallback.spi.LocalLlmEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * 可编译、可运行的演示 App：不依赖 ML Kit / LiteRT-LM / 任何真实网络。
 *
 * 三个场景分别验证：
 *  1. Gemini Nano 不可用 + 主本地模型加载失败 → 自动降级到更小的本地模型
 *  2. 流式生成中途失败 → 发出 STREAM_RESTART 并从下一个后端重发完整 prompt
 *  3. allowCloud=false 的隐私请求 → 本地全挂时直接失败，绝不上云
 *
 * 真实引擎接入见 docs/sample/adapters/（参考实现，不参与编译）。
 */
class MainActivity : Activity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        output = TextView(this).apply {
            setPadding(48, 48, 48, 48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#111111"))
            text = "运行中…"
        }
        setContentView(ScrollView(this).apply { addView(output) })

        uiScope.launch {
            val report = StringBuilder()
            runCatching {
                scenarioDegradeOnLoadFailure(report)
                scenarioMidStreamRestart(report)
                scenarioPrivacyRequest(report)
            }.onFailure { report.appendLine("demo crashed: ${it.stackTraceToString().take(600)}") }
            output.text = report.toString()
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 场景 1

    private suspend fun scenarioDegradeOnLoadFailure(report: StringBuilder) {
        val client: ModelClient = resilientModelClient {
            scope = uiScope
            policy { autoRecoverLocal = false }

            // Nano 由系统 AICore 托管：这里用探针模拟「不可用」
            nano(availabilityProbe = UnavailableProbe) {
                FakeEngine("gemini-nano", "nano-ok")
            }
            // 主模型：模拟加载失败（文件缺失 / OOM / NPU 初始化失败）
            litert(id = "litert-main", modelPath = "assets://gemma-e2b.bin", priority = 10) {
                FakeEngine("litert-main", "主模型回答", failOnLoad = true)
            }
            // 小模型兜底
            litert(id = "litert-small", modelPath = "assets://gemma-tiny.bin", priority = 20) {
                FakeEngine("litert-small", "小模型兜底回答")
            }
            // 云端兜底：没有 key 时探针直接判不可用，演示里不会发起真实请求
            cloud(
                id = "cloud-demo",
                protocol = CloudProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://example.invalid/v1",
                model = "demo-model",
            ) { null }
        }

        report.appendLine("== 场景 1：Nano 不可用 + 主模型加载失败 ==")
        val result = client.generate(
            GenerateRequest(
                messages = listOf(
                    ChatMessage(Role.SYSTEM, "你是一个简洁的助手"),
                    ChatMessage(Role.USER, "你好"),
                ),
                maxOutputTokens = 64,
            ),
        )
        report.appendLine("active backend = ${result.backendId.value}")
        report.appendLine("text = ${result.text}")
        result.attempts.forEach { attempt ->
            report.appendLine("  - ${attempt.backendId.value} ok=${attempt.ok} ${attempt.error ?: ""}")
        }
        report.appendLine("degraded = ${client.routeState.value.degraded}")
        report.appendLine()
        client.close()
    }

    // ---------------------------------------------------------------- 场景 2

    private suspend fun scenarioMidStreamRestart(report: StringBuilder) {
        val client: ModelClient = resilientModelClient {
            scope = uiScope
            policy {
                autoRecoverLocal = false
                restartStreamOnMidStreamFailure = true
                failFastMidStream = false
            }
            litert(id = "litert-big", modelPath = "assets://big.bin", priority = 10) {
                FakeEngine("litert-big", "这是会中途挂掉的长回答", failAfterChunks = 1)
            }
            litert(id = "litert-small", modelPath = "assets://small.bin", priority = 20) {
                FakeEngine("litert-small", "完整回答")
            }
        }

        report.appendLine("== 场景 2：流式中途失败 → STREAM_RESTART ==")
        val emitted = StringBuilder()
        var restarts = 0
        client.stream(GenerateRequest(messages = listOf(ChatMessage(Role.USER, "讲个故事")))).collect { chunk ->
            when (chunk.signal) {
                ChunkSignal.STREAM_RESTART -> {
                    restarts++
                    emitted.setLength(0) // 上层清空已显示的前缀，等待新后端重发
                }
                ChunkSignal.TEXT -> emitted.append(chunk.textDelta)
                ChunkSignal.DONE -> Unit
            }
        }
        report.appendLine("restart signals = $restarts")
        report.appendLine("final text = ${emitted}")
        report.appendLine()
        client.close()
    }

    // ---------------------------------------------------------------- 场景 3

    private suspend fun scenarioPrivacyRequest(report: StringBuilder) {
        val client: ModelClient = resilientModelClient {
            scope = uiScope
            policy { autoRecoverLocal = false }
            litert(id = "litert-main", modelPath = "assets://broken.bin", priority = 10) {
                FakeEngine("litert-main", "x", failOnLoad = true)
            }
            cloud(
                id = "cloud-demo",
                protocol = CloudProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://example.invalid/v1",
                model = "demo-model",
            ) { null }
        }

        report.appendLine("== 场景 3：allowCloud=false 隐私请求 ==")
        try {
            client.generate(
                GenerateRequest(
                    messages = listOf(ChatMessage(Role.USER, "敏感内容")),
                    allowCloud = false,
                ),
            )
            report.appendLine("unexpected success")
        } catch (e: AllBackendsFailedException) {
            report.appendLine("expected failure: ${e.attempts.size} attempt(s), reason=${e.message?.take(120)}")
        }
        client.close()
    }

    // ---------------------------------------------------------------- 演示用 Fake

    private object UnavailableProbe : AvailabilityProbe {
        override suspend fun status(spec: ModelSpec): Availability = Availability.UNAVAILABLE
    }

    private class FakeEngine(
        private val id: String,
        private val reply: String,
        private val failOnLoad: Boolean = false,
        private val failAfterChunks: Int? = null,
    ) : LocalLlmEngine {

        override suspend fun load(spec: ModelSpec) {
            if (failOnLoad) throw ModelLoadException(spec.id, "simulated load failure")
        }

        override suspend fun generateOnce(request: GenerateRequest): String = reply

        override fun generateStream(request: GenerateRequest): Flow<String> = flow {
            reply.chunked(4).forEachIndexed { index, part ->
                if (failAfterChunks != null && index >= failAfterChunks) {
                    throw BackendUnavailableException(ModelId(id), "simulated mid-stream failure")
                }
                emit(part)
            }
        }

        override suspend fun unload() = Unit
    }
}