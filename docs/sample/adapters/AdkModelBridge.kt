package sample.adapters

/*
 * 把 ModelClient 接到 ADK 的模型接口。
 *
 * 不同 ADK 版本（ADK for Kotlin / KMP、Java ADK、各 integrations 模块）的模型抽象签名并不一致，
 * 这里不假定具体类名，只给出「三处对齐点」。把它当作模板复制进你的工程即可。
 *
 * 对齐点：
 *   1. 继承/实现你所用版本的 BaseLlm / Llm 接口（如 BaseLlm(modelName=...)）
 *   2. 把 ADK 的 LlmRequest(contents/instruction/tools) 转成 GenerateRequest
 *   3. 把 ModelChunk 转成 LlmResponse / PartialResponse（含 functionCall）
 */

import io.github.adk.android.fallback.api.ChatMessage
import io.github.adk.android.fallback.api.ChunkSignal
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelClient
import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.api.Role
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/** 最小可用的 ADK 风格适配器；把下面的 String 换成你版本的 LlmResponse 类型即可 */
class AdkStyleModelAdapter(
    private val client: ModelClient,
    private val defaultMaxTokens: Int = 1024,
) {

    suspend fun generateContent(prompt: String, system: String? = null): String {
        val messages = buildList {
            if (!system.isNullOrBlank()) add(ChatMessage(Role.SYSTEM, system))
            add(ChatMessage(Role.USER, prompt))
        }
        return client.generate(GenerateRequest(messages, maxOutputTokens = defaultMaxTokens)).text
    }

    fun generateContentStream(prompt: String, system: String? = null): Flow<String> {
        val messages = buildList {
            if (!system.isNullOrBlank()) add(ChatMessage(Role.SYSTEM, system))
            add(ChatMessage(Role.USER, prompt))
        }
        return client.stream(GenerateRequest(messages, maxOutputTokens = defaultMaxTokens))
            .filter { it.signal == ChunkSignal.TEXT }
            .map { it.textDelta }
    }
}

/* ---------------------------------------------------------------------------
 * 实际接到 ADK 时大致长这样（签名按你锁定的版本改）：
 *
 * class FallbackLlm(private val client: ModelClient) : BaseLlm(modelName = "adk-fallback") {
 *
 *     override fun generateContentAsync(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
 *         val generateRequest = GenerateRequest(
 *             messages = request.contents.map { content ->
 *                 ChatMessage(
 *                     role = when (content.role) { "model" -> Role.MODEL; "system" -> Role.SYSTEM; else -> Role.USER },
 *                     text = content.parts.joinToString("") { it.text.orEmpty() },
 *                 )
 *             },
 *             maxOutputTokens = request.config?.maxOutputTokens ?: 1024,
 *             temperature = request.config?.temperature ?: 0.7f,
 *             toolsJson = request.tools?.toJsonArrayString(),   // 对齐点：ADK 工具声明 -> 协议 JSON
 *             requestId = request.invocationId ?: UUID.randomUUID().toString(),
 *         )
 *
 *         client.stream(generateRequest).collect { chunk ->
 *             when (chunk.signal) {
 *                 ChunkSignal.STREAM_RESTART -> emit(LlmResponse.clearPartial())  // 让 UI/会话清空前缀
 *                 ChunkSignal.TEXT -> emit(LlmResponse.builder().partialText(chunk.textDelta).build())
 *                 ChunkSignal.DONE -> Unit
 *             }
 *         }
 *     }
 * }
 *
 * 然后在 Agent 里：
 *   val agent = LlmAgent(model = FallbackLlm(client), name = "...", instruction = "...", tools = ...)
 *
 * 关键点：Agent 逻辑里没有任何 if (nanoAvailable) 分支；
 * 模型选择、降级、恢复都由 FallbackLlm 背后的 ModelClient 完成。
 * --------------------------------------------------------------------------- */

/** 手动热切换示例（模型下载完成 / 用户切换「性能模式」时调用） */
suspend fun onModelDownloaded(client: ModelClient, modelId: ModelId) {
    client.invalidate(modelId)          // 清掉旧的不可用缓存
    client.reload(modelId)              // 重新加载 .litertlm
    client.setPreferred(modelId)        // 立即把流量切过去；传 null 可恢复自动策略
}
