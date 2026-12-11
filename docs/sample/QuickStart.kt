package sample

/*
 * 完整接入示例（复制到 app 模块）。
 * 说明：sample/ 下的文件不参与 library 编译，端侧 SDK 依赖由 app 模块提供。
 */

import android.content.Context
import io.github.adk.android.fallback.api.ChatMessage
import io.github.adk.android.fallback.api.ChunkSignal
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelClient
import io.github.adk.android.fallback.api.ModelTier
import io.github.adk.android.fallback.api.Role
import io.github.adk.android.fallback.config.CloudProtocol
import io.github.adk.android.fallback.config.resilientModelClient
import io.github.adk.android.fallback.device.AndroidDeviceSignalProvider
import io.github.adk.android.fallback.device.AndroidLogFallbackLogger
import io.github.adk.android.fallback.observability.FallbackEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import sample.adapters.MediaPipeLlmInferenceEngine
import sample.adapters.MlKitGeminiNanoEngine
import sample.adapters.MlKitNanoAvailabilityProbe

fun buildClient(appContext: Context, apiKeys: () -> String?): ModelClient = resilientModelClient {

    // 让 probe / load 跑在后台线程（库内默认 Dispatchers.Default）
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    deviceSignals = AndroidDeviceSignalProvider(appContext)
    logger = AndroidLogFallbackLogger()

    // 1) Gemini Nano（系统托管，不可手动下载；不可用时自动跳过）
    nano(
        id = "gemini-nano",
        priority = 0,
        availabilityProbe = MlKitNanoAvailabilityProbe {
            // TODO 对齐你锁定的 genai-prompt 版本，例如 Generation.getClient().checkStatus().name
            "AVAILABLE"
        },
    ) { MlKitGeminiNanoEngine() }

    // 2) 主力 LiteRT 模型
    litert(
        id = "gemma-e2b",
        modelPath = "/data/user/0/<pkg>/files/gemma-e2b.litertlm",
        tier = ModelTier.PRIMARY,
        priority = 10,
    ) { spec ->
        MediaPipeLlmInferenceEngine(appContext, spec.tags.getValue("modelPath"))
    }

    // 3) 更小的本地模型：加载失败 / OOM 时的本地兜底
    litert(
        id = "gemma-e2b-tiny",
        modelPath = "/data/user/0/<pkg>/files/gemma-e2b-int4.litertlm",
        tier = ModelTier.SMALL,
        priority = 20,
    ) { spec ->
        MediaPipeLlmInferenceEngine(appContext, spec.tags.getValue("modelPath"))
    }

    // 4) 云端兜底（可配多个，按 priority 依次尝试）
    cloud(
        id = "cloud-openai",
        protocol = CloudProtocol.OPENAI_CHAT_COMPLETIONS,
        baseUrl = "https://api.openai.com/v1",
        model = "gpt-4o-mini",
        priority = 900,
    ) { apiKeys() }

    cloud(
        id = "cloud-gemini",
        protocol = CloudProtocol.GEMINI_GENERATE_CONTENT,
        baseUrl = "https://generativelanguage.googleapis.com",
        model = "gemini-2.5-flash",
        priority = 950,
    ) { apiKeys() }

    policy {
        maxBackendSwitches = 3          // 最多 4 次尝试
        requestDeadlineMs = 25_000
        restartStreamOnMidStreamFailure = true
        autoRecoverLocal = true
        recoverProbeIntervalMs = 5 * 60_000L
    }

    health {
        probeTimeoutMs = 1_500
        failureThreshold = 2
        cooldownMs = 30_000
        loadFailureCooldownMs = 60_000
        warmupPrompt = null             // 想要更严格可填 "ping"，会增加首包延迟
    }
}

/** Agent / ViewModel 侧：完全不知道背后用的是 Nano、LiteRT 还是云端 */
fun runAgentTurn(client: ModelClient, scope: CoroutineScope, userText: String, render: (String, Boolean) -> Unit) {
    scope.launch {
        val request = GenerateRequest(
            messages = listOf(
                ChatMessage(Role.SYSTEM, "你是一个简洁的助手"),
                ChatMessage(Role.USER, userText),
            ),
            maxOutputTokens = 512,
        )
        val sb = StringBuilder()
        client.stream(request).collect { chunk ->
            when (chunk.signal) {
                ChunkSignal.STREAM_RESTART -> {
                    // 本地模型吐了一半挂了：清空前缀，等待新后端重发完整结果
                    sb.clear()
                    render("", true)
                }
                ChunkSignal.TEXT -> {
                    sb.append(chunk.textDelta)
                    render(sb.toString(), false)
                }
                ChunkSignal.DONE -> Unit
            }
        }
    }
}

/** 订阅回退事件，做埋点 / 「当前使用云端」提示 */
fun observeFallbacks(client: ModelClient, scope: CoroutineScope, onDegrade: (String) -> Unit) {
    scope.launch {
        client.events.collect { event ->
            if (event is FallbackEvent.BackendFallback) {
                onDegrade("${event.from?.value ?: "start"} -> ${event.to.value}: ${event.cause}")
            }
        }
    }
}

/** 单次隐私请求：禁止回退到云端；本地全挂就直接失败，不偷偷上传 */
suspend fun privateTurn(client: ModelClient, text: String): String = client.generate(
    GenerateRequest(
        messages = listOf(ChatMessage(Role.USER, text)),
        allowCloud = false,
    ),
).text
