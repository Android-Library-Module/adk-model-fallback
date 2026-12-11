package io.github.adk.android.fallback.backends

import io.github.adk.android.fallback.api.BackendUnavailableException
import io.github.adk.android.fallback.api.ChatMessage
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.api.Role
import io.github.adk.android.fallback.config.CloudEndpointConfig
import io.github.adk.android.fallback.config.CloudProtocol
import io.github.adk.android.fallback.health.ProbeResult
import io.github.adk.android.fallback.spi.Availability
import io.github.adk.android.fallback.spi.HttpExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 云端兜底后端：同一套 GenerateRequest 按协议转成 OpenAI / Gemini / Anthropic 报文。
 * 不做 SDK 绑定，只要实现 HttpExecutor 就能替换传输层（Cronet / Ktor / 单测 Fake）。
 */
internal class CloudApiBackend(
    private val endpoint: CloudEndpointConfig,
    private val http: HttpExecutor,
) : ModelBackend {

    override val spec: ModelSpec get() = endpoint.spec

    override suspend fun probe(force: Boolean): ProbeResult {
        val started = System.currentTimeMillis()
        val key = endpoint.apiKeyProvider()
        if (key.isNullOrBlank()) {
            return ProbeResult(spec.id, false, Availability.UNAVAILABLE, System.currentTimeMillis() - started, "missing api key")
        }
        if (!endpoint.probeWithWarmup) {
            // 默认不发计费请求，只做凭据/配置校验；真实可用性由首次调用 + 熔断兜底
            return ProbeResult(spec.id, true, Availability.AVAILABLE, System.currentTimeMillis() - started)
        }
        return try {
            val warm = GenerateRequest(
                messages = listOf(ChatMessage(Role.USER, "ping")),
                maxOutputTokens = 1,
            )
            http.executeJson(url(stream = false, key), headers(key), buildBody(warm, stream = false).toString())
            ProbeResult(spec.id, true, Availability.AVAILABLE, System.currentTimeMillis() - started)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ProbeResult(spec.id, false, Availability.UNAVAILABLE, System.currentTimeMillis() - started, t.message)
        }
    }

    override suspend fun generateOnce(request: GenerateRequest): String {
        val key = requireKey()
        val raw = http.executeJson(url(stream = false, key), headers(key), buildBody(request, stream = false).toString())
        return parseOnce(raw)
    }

    override fun generateStream(request: GenerateRequest): Flow<String> = flow {
        val key = requireKey()
        var done = false
        http.executeSse(url(stream = true, key), headers(key), buildBody(request, stream = true).toString())
            .collect { data ->
                if (done) return@collect
                val frame = parseDelta(data) ?: return@collect
                if (frame.text.isNotEmpty()) emit(frame.text)
                if (frame.done) done = true
            }
    }

    /** 云端无需加载；reload 语义上等价于「立即重新探测」 */
    override suspend fun reload(): Boolean = probe(force = true).ok

    override suspend fun close() = Unit

    // ---------------------------------------------------------------- 报文构造

    private fun requireKey(): String = endpoint.apiKeyProvider()?.takeIf { it.isNotBlank() }
        ?: throw BackendUnavailableException(spec.id, "missing api key")

    private fun url(stream: Boolean, key: String): String {
        val base = endpoint.baseUrl.trimEnd('/')
        return when (endpoint.protocol) {
            CloudProtocol.OPENAI_CHAT_COMPLETIONS -> "$base/chat/completions"
            CloudProtocol.ANTHROPIC_MESSAGES -> "$base/v1/messages"
            CloudProtocol.GEMINI_GENERATE_CONTENT -> {
                val action = if (stream) "streamGenerateContent?alt=sse&key=" else "generateContent?key="
                "$base/v1beta/models/${endpoint.remoteModel}:$action${URLEncoder.encode(key, "UTF-8")}"
            }
        }
    }

    private fun headers(key: String): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        putAll(endpoint.extraHeaders)
        when (endpoint.protocol) {
            CloudProtocol.OPENAI_CHAT_COMPLETIONS -> put("Authorization", "Bearer $key")
            CloudProtocol.ANTHROPIC_MESSAGES -> {
                put("x-api-key", key)
                put("anthropic-version", "2023-06-01")
            }
            CloudProtocol.GEMINI_GENERATE_CONTENT -> Unit // key 放在 query
        }
    }

    private fun buildBody(request: GenerateRequest, stream: Boolean): JSONObject = JSONObject().apply {
        val systemText = request.messages
            .filter { it.role == Role.SYSTEM }
            .joinToString("\n") { it.text }

        when (endpoint.protocol) {
            CloudProtocol.OPENAI_CHAT_COMPLETIONS -> {
                put("model", endpoint.remoteModel)
                put("stream", stream)
                put("max_tokens", request.maxOutputTokens)
                put("temperature", request.temperature.toDouble())
                put("top_p", request.topP.toDouble())
                val arr = JSONArray()
                request.messages.forEach { m ->
                    arr.put(JSONObject().put("role", openAiRole(m.role)).put("content", decorateTool(m)))
                }
                put("messages", arr)
                if (request.stopSequences.isNotEmpty()) put("stop", JSONArray(request.stopSequences))
                request.toolsJson?.let { put("tools", JSONArray(it)) }
            }

            CloudProtocol.ANTHROPIC_MESSAGES -> {
                put("model", endpoint.remoteModel)
                put("stream", stream)
                put("max_tokens", request.maxOutputTokens)
                put("temperature", request.temperature.toDouble())
                put("top_p", request.topP.toDouble())
                if (systemText.isNotEmpty()) put("system", systemText)
                val arr = JSONArray()
                request.messages.filter { it.role != Role.SYSTEM }.forEach { m ->
                    arr.put(
                        JSONObject()
                            .put("role", if (m.role == Role.MODEL) "assistant" else "user")
                            .put("content", decorateTool(m)),
                    )
                }
                put("messages", arr)
                if (request.stopSequences.isNotEmpty()) put("stop_sequences", JSONArray(request.stopSequences))
                request.toolsJson?.let { put("tools", JSONArray(it)) }
            }

            CloudProtocol.GEMINI_GENERATE_CONTENT -> {
                val contents = JSONArray()
                request.messages.filter { it.role != Role.SYSTEM }.forEach { m ->
                    contents.put(
                        JSONObject()
                            .put("role", if (m.role == Role.MODEL) "model" else "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", decorateTool(m)))),
                    )
                }
                put("contents", contents)
                if (systemText.isNotEmpty()) {
                    put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText))))
                }
                put(
                    "generationConfig",
                    JSONObject()
                        .put("maxOutputTokens", request.maxOutputTokens)
                        .put("temperature", request.temperature.toDouble())
                        .put("topP", request.topP.toDouble())
                        .apply { if (request.stopSequences.isNotEmpty()) put("stopSequences", JSONArray(request.stopSequences)) },
                )
                // Gemini 的 function calling 结构与 OpenAI 不同，按你使用的 ADK 工具声明转换后透传
                request.toolsJson?.let { put("tools", JSONArray(it)) }
            }
        }
    }

    private fun decorateTool(m: ChatMessage): String =
        if (m.role == Role.TOOL) "[tool:${m.name ?: "unknown"}] ${m.text}" else m.text

    private fun openAiRole(role: Role): String = when (role) {
        Role.SYSTEM -> "system"
        Role.USER -> "user"
        Role.MODEL -> "assistant"
        // OpenAI 的 tool role 需要 tool_call_id；ADK 未透传时降级成 user，避免 400
        Role.TOOL -> "user"
    }

    // ---------------------------------------------------------------- 响应解析

    private fun parseOnce(raw: String): String = try {
        val root = JSONObject(raw)
        when (endpoint.protocol) {
            CloudProtocol.OPENAI_CHAT_COMPLETIONS -> root
                .getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")

            CloudProtocol.ANTHROPIC_MESSAGES -> {
                val arr = root.getJSONArray("content")
                (0 until arr.length()).joinToString("") { i ->
                    arr.optJSONObject(i)?.optString("text").orEmpty()
                }
            }

            CloudProtocol.GEMINI_GENERATE_CONTENT -> {
                val parts = root.getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                (0 until parts.length()).joinToString("") { i ->
                    parts.optJSONObject(i)?.optString("text").orEmpty()
                }
            }
        }
    } catch (t: Throwable) {
        throw BackendUnavailableException(spec.id, "bad response: ${t.message}; raw=${raw.take(200)}", t)
    }

    private data class SseFrame(val text: String, val done: Boolean)

    /** 返回 null 表示未知/心跳事件，直接忽略 */
    private fun parseDelta(data: String): SseFrame? {
        if (data.isBlank()) return null
        if (data == "[DONE]") return SseFrame("", true)
        return try {
            val root = JSONObject(data)
            when (endpoint.protocol) {
                CloudProtocol.OPENAI_CHAT_COMPLETIONS -> {
                    val choices = root.optJSONArray("choices") ?: return null
                    val choice = choices.optJSONObject(0) ?: return null
                    val text = choice.optJSONObject("delta")?.optString("content").orEmpty()
                    SseFrame(text, choice.optString("finish_reason").isNotEmpty())
                }
                CloudProtocol.ANTHROPIC_MESSAGES -> when (root.optString("type")) {
                    "content_block_delta" -> SseFrame(root.optJSONObject("delta")?.optString("text").orEmpty(), false)
                    "message_stop" -> SseFrame("", true)
                    else -> null
                }
                CloudProtocol.GEMINI_GENERATE_CONTENT -> {
                    val candidates = root.optJSONArray("candidates") ?: return null
                    val candidate = candidates.optJSONObject(0) ?: return null
                    val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
                    val text = parts?.let { p ->
                        (0 until p.length()).joinToString("") { i -> p.optJSONObject(i)?.optString("text").orEmpty() }
                    }.orEmpty()
                    SseFrame(text, candidate.optString("finishReason").isNotEmpty())
                }
            }
        } catch (t: Throwable) {
            null // ping / 非 JSON 事件
        }
    }
}
