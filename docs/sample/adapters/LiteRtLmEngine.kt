package sample.adapters

/*
 * 参考实现，不参与 library 模块编译。
 *
 * 现状提醒：MediaPipe LLM Inference API (com.google.mediapipe:tasks-genai) 已标记 deprecated，
 * 官方建议迁移 LiteRT-LM；而 LiteRT-LM Kotlin SDK 目前仍是 0.x（API 可能变动）。
 * 所以本模块用 SPI 把「引擎实现」留给你：切换 SDK 时只改这个文件，路由层零改动。
 *
 * 当前可工作示例：MediaPipeLlmInferenceEngine（过渡期可用）
 *   implementation("com.google.mediapipe:tasks-genai:0.10.35")
 *
 * 迁移到 LiteRT-LM 时：
 *   implementation("com.google.ai.edge.litertlm:litertlm-android:0.18.0")  // 版本以 Google Maven 为准
 *   把 LiteRtLmEngine 里的 TODO 三处按实际 SDK 对齐，其余接口不用动。
 */

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelLoadException
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.spi.LocalLlmEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import java.io.File

/** 过渡期实现：MediaPipe LLM Inference（.task / .bin 模型） */
class MediaPipeLlmInferenceEngine(
    private val context: Context,
    private val modelPath: String,
) : LocalLlmEngine {

    private var llm: LlmInference? = null

    override suspend fun load(spec: ModelSpec) = withContext(Dispatchers.IO) {
        if (!File(modelPath).exists()) {
            throw ModelLoadException(spec.id, "model file missing: $modelPath")
        }
        try {
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelPath)
                .setMaxTokens(spec.maxContextTokens)
                .build()
            llm = LlmInference.createFromOptions(context, options)
        } catch (t: Throwable) {
            throw ModelLoadException(spec.id, "LlmInference init failed: ${t.message}", t)
        }
    }

    override suspend fun generateOnce(request: GenerateRequest): String = withContext(Dispatchers.IO) {
        llm?.generateResponse(request.promptText())
            ?: throw ModelLoadException(
                io.github.adk.android.fallback.api.ModelId("litert"),
                "engine not loaded",
            )
    }

    override fun generateStream(request: GenerateRequest): Flow<String> = callbackFlow {
        val engine = llm
        if (engine == null) {
            close(IllegalStateException("engine not loaded"))
            return@callbackFlow
        }
        val listener = LlmInference.ProgressListener { partialResult, done ->
            trySend(partialResult)
            if (done) close()
        }
        try {
            engine.generateResponseAsync(request.promptText(), listener)
        } catch (t: Throwable) {
            close(t)
        }
        awaitClose { /* 如需取消底层 inference，在这里调用 engine 的 cancel API */ }
    }

    override suspend fun unload() = withContext(Dispatchers.IO) {
        llm?.close()
        llm = null
    }
}

/**
 * LiteRT-LM 版骨架（复制后按实际 0.x SDK 对齐三个 TODO 即可）：
 *
 * class LiteRtLmEngine(context: Context, modelPath: String) : LocalLlmEngine {
 *     private var engine: com.google.ai.edge.litertlm.Engine? = null   // TODO(1) 实际类名/包名
 *
 *     override suspend fun load(spec: ModelSpec) = withContext(Dispatchers.IO) {
 *         if (!File(modelPath).exists()) throw ModelLoadException(spec.id, "missing .litertlm")
 *         engine = Engine.create(context, EngineConfig(modelPath = modelPath))  // TODO(2) 构造方式
 *     }
 *
 *     override suspend fun generateOnce(request: GenerateRequest): String =
 *         generateStream(request).toList().joinToString("")                     // TODO(3) 或走同步 API
 *
 *     override fun generateStream(request: GenerateRequest): Flow<String> = flow {
 *         val conversation = engine!!.createConversation(ConversationConfig()) // TODO(3)
 *         emitAll(conversation.sendMessageAsync(request.promptText()).map { it.text })
 *     }
 *
 *     override suspend fun unload() { engine?.close(); engine = null }
 * }
 *
 * 对齐要点：
 *  - .litertlm 文件放 assets 或首次启动下载到 app 私有目录，再取绝对路径；
 *  - load() 必须放在 Dispatchers.IO（底层是 C++ 绑定，可能耗时数秒）；
 *  - 若 SDK 的 Flow 是冷流且每次 collect 都会重跑推理，generateOnce 不要重复 collect。
 */
