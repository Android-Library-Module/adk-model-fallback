package io.github.adk.android.fallback.api

import java.util.UUID

/** 后端唯一标识，例如 "gemini-nano" / "gemma-e2b" / "cloud-openai" */
@JvmInline
value class ModelId(val value: String)

enum class BackendKind { GEMINI_NANO, LITERT_LM, CLOUD }

/** 用于策略排序：PRIMARY > SMALL > CLOUD（数值仅用于展示，实际优先级看 ModelSpec.priority） */
enum class ModelTier { PRIMARY, SMALL, CLOUD }

enum class Role { SYSTEM, USER, MODEL, TOOL }

enum class FinishReason { STOP, MAX_TOKENS, CANCELLED, ERROR }

/**
 * 流式 chunk 的信号类型。
 * 关键设计：本地模型吐了一半后挂掉，不能静默把云端结果续在后面。
 * 回退前会先发一个 STREAM_RESTART，让 UI / Agent 清空已显示的前缀。
 */
enum class ChunkSignal { TEXT, STREAM_RESTART, DONE }

data class ModelSpec(
    val id: ModelId,
    val kind: BackendKind,
    val displayName: String,
    val tier: ModelTier = ModelTier.PRIMARY,
    /** 静态优先级，越小越优先 */
    val priority: Int = 0,
    val maxContextTokens: Int = 4096,
    val supportsStreaming: Boolean = true,
    val requiresNetwork: Boolean = kind == BackendKind.CLOUD,
    val tags: Map<String, String> = emptyMap(),
)

data class ChatMessage(
    val role: Role,
    val text: String,
    val name: String? = null,
)

/**
 * Agent 侧唯一的请求对象。与具体 SDK 解耦：本地引擎用 promptText()，
 * 云端后端按各自协议转成 messages / contents。
 */
data class GenerateRequest(
    val messages: List<ChatMessage>,
    val maxOutputTokens: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.95f,
    val stopSequences: List<String> = emptyList(),
    val requestId: String = UUID.randomUUID().toString(),
    val metadata: Map<String, String> = emptyMap(),
    /** 单次隐私开关：false 时本次请求绝不回退到云端 */
    val allowCloud: Boolean = true,
    /** ADK function calling 的 tools 定义（JSON 数组字符串），按协议透传 */
    val toolsJson: String? = null,
) {
    /** 给不支持 chat 结构的端侧引擎拼接纯文本 prompt */
    fun promptText(): String = buildString {
        for (m in messages) {
            val prefix = when (m.role) {
                Role.SYSTEM -> "System"
                Role.USER -> "User"
                Role.MODEL -> "Model"
                Role.TOOL -> "Tool"
            }
            append(prefix).append(": ").append(m.text).append('\n')
        }
        append("Model: ")
    }
}

data class ModelChunk(
    val requestId: String,
    val backendId: ModelId,
    val seq: Long,
    val textDelta: String = "",
    val signal: ChunkSignal = ChunkSignal.TEXT,
    val finishReason: FinishReason? = null,
    /** STREAM_RESTART 时告知上层丢弃了多少个已吐出的 chunk */
    val discardedChunks: Int = 0,
    /** 本次流是从哪个后端重启过来的 */
    val restartedFrom: ModelId? = null,
)

data class AttemptRecord(
    val backendId: ModelId,
    val ok: Boolean,
    val error: String? = null,
    val elapsedMs: Long = 0L,
)

data class GenerateResult(
    val requestId: String,
    val backendId: ModelId,
    val text: String,
    val attempts: List<AttemptRecord>,
    val elapsedMs: Long,
)
