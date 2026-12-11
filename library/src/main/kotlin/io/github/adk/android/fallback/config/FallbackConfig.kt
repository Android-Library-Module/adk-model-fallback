package io.github.adk.android.fallback.config

import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.spi.AvailabilityProbe
import io.github.adk.android.fallback.spi.EngineFactory

enum class CloudProtocol {
    OPENAI_CHAT_COMPLETIONS,
    GEMINI_GENERATE_CONTENT,
    ANTHROPIC_MESSAGES,
}

data class LocalBackendConfig(
    val spec: ModelSpec,
    val engineFactory: EngineFactory,
    val availabilityProbe: AvailabilityProbe? = null,
    val warmupPrompt: String? = null,
)

data class CloudEndpointConfig(
    val spec: ModelSpec,
    val protocol: CloudProtocol,
    val baseUrl: String,
    val remoteModel: String,
    /** 每次调用时取，便于密钥轮换；返回 null 视为该后端不可用 */
    val apiKeyProvider: () -> String?,
    val extraHeaders: Map<String, String> = emptyMap(),
    /** true 时 probe 会发一个 maxOutputTokens=1 的真实请求（会产生计费） */
    val probeWithWarmup: Boolean = false,
)

data class PolicyConfig(
    /** 首次尝试之外，最多再切换几个后端；3 = 最多 4 次尝试 */
    val maxBackendSwitches: Int = 3,
    val requestDeadlineMs: Long = 30_000L,
    /** 已吐出部分 token 后失败：发 STREAM_RESTART 并从下一个后端重发完整 prompt */
    val restartStreamOnMidStreamFailure: Boolean = true,
    /** true 则中途失败直接抛错，绝不拼接两个后端的结果 */
    val failFastMidStream: Boolean = false,
    /** 4xx / 参数错误类失败是否也换后端（默认否，换后端同样会失败） */
    val retryOnBadRequest: Boolean = false,
    /** 降级到云端后后台周期性探测本地，恢复后自动切回 */
    val autoRecoverLocal: Boolean = true,
    val recoverProbeIntervalMs: Long = 5 * 60_000L,
    /** 低内存/低电量时对 PRIMARY 本地模型的惩罚分 */
    val constrainedDevicePenalty: Int = 200,
    val offlineCloudPenalty: Int = 1_000,
    val circuitOpenPenalty: Int = 10_000,
)

data class HealthConfig(
    val probeTimeoutMs: Long = 2_000L,
    val probeTtlMs: Long = 30_000L,
    /** 本地模型 load 失败后的冷却，避免反复触发 OOM */
    val loadFailureCooldownMs: Long = 60_000L,
    val failureThreshold: Int = 2,
    val cooldownMs: Long = 30_000L,
    /** 所有本地后端共用的轻量 warmup prompt；null 表示只做 load 检查 */
    val warmupPrompt: String? = null,
)
