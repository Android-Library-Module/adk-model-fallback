package io.github.adk.android.fallback.routing

import io.github.adk.android.fallback.api.BackendKind
import io.github.adk.android.fallback.api.BackendTimeoutException
import io.github.adk.android.fallback.api.BackendUnavailableException
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.api.ModelLoadException
import io.github.adk.android.fallback.api.ModelTier
import io.github.adk.android.fallback.backends.ModelBackend
import io.github.adk.android.fallback.config.PolicyConfig
import io.github.adk.android.fallback.device.DeviceSignalsSnapshot
import io.github.adk.android.fallback.health.BackendHealth
import io.github.adk.android.fallback.health.HealthState
import kotlinx.coroutines.CancellationException

internal data class RetryDecision(
    val retry: Boolean,
    val restartStream: Boolean = false,
    val reason: String? = null,
)

/**
 * 路由策略端口。@Internal — 涉及内部后端端口 [ModelBackend]，不作为公共 API 暴露；
 * 外部定制走 config 里的 `policy { ... }` DSL。
 */
internal interface FallbackPolicy {
    /**
     * 每次请求重新排序：静态优先级 + 人工热切换 + 熔断/延迟/设备信号动态降权。
     * 隐私开关 allowCloud=false 时直接把云端候选剔除。
     */
    fun rank(
        candidates: List<ModelBackend>,
        request: GenerateRequest,
        health: Map<ModelId, BackendHealth>,
        signals: DeviceSignalsSnapshot,
        preferred: ModelId?,
    ): List<ModelBackend>

    /** 失败后是否继续回退，以及是否需要向上游发 STREAM_RESTART */
    fun shouldRetryAfter(error: Throwable, emittedChunks: Int, request: GenerateRequest): RetryDecision
}

internal class DefaultFallbackPolicy(
    private val cfg: PolicyConfig = PolicyConfig(),
) : FallbackPolicy {

    override fun rank(
        candidates: List<ModelBackend>,
        request: GenerateRequest,
        health: Map<ModelId, BackendHealth>,
        signals: DeviceSignalsSnapshot,
        preferred: ModelId?,
    ): List<ModelBackend> = candidates
        .filter { request.allowCloud || it.spec.kind != BackendKind.CLOUD }
        .sortedWith(compareBy<ModelBackend> { score(it, health, signals, preferred) }.thenBy { it.spec.id.value })

    private fun score(
        backend: ModelBackend,
        health: Map<ModelId, BackendHealth>,
        signals: DeviceSignalsSnapshot,
        preferred: ModelId?,
    ): Int {
        val spec = backend.spec
        val h = health[spec.id]
        var score = spec.priority

        if (preferred != null && preferred == spec.id) score -= 10_000
        score += (h?.consecutiveFailures ?: 0) * 50
        if (h?.state == HealthState.CIRCUIT_OPEN) score += cfg.circuitOpenPenalty
        if (h?.state == HealthState.DEGRADED) score += 100
        h?.p50LatencyMs?.let { score += (it / 50L).toInt() }

        if (!signals.networkAvailable && spec.requiresNetwork) score += cfg.offlineCloudPenalty
        val constrained = signals.lowMemory || signals.batteryLow || signals.thermalThrottled
        if (constrained && spec.tier == ModelTier.PRIMARY) score += cfg.constrainedDevicePenalty

        return score
    }

    override fun shouldRetryAfter(error: Throwable, emittedChunks: Int, request: GenerateRequest): RetryDecision {
        if (error is CancellationException) return RetryDecision(false, reason = "coroutine cancelled")

        // 已经吐过 token：语义上不能静默续接，必须显式重启或直接失败
        if (emittedChunks > 0) {
            if (cfg.failFastMidStream) return RetryDecision(false, reason = "failFastMidStream")
            if (cfg.restartStreamOnMidStreamFailure) {
                return RetryDecision(true, restartStream = true, reason = "mid-stream failure, restart from scratch")
            }
            return RetryDecision(false, reason = "mid-stream failure, restart disabled")
        }

        return when (error) {
            is ModelLoadException,
            is BackendUnavailableException,
            is BackendTimeoutException -> RetryDecision(true, reason = error.message)

            is IllegalArgumentException -> RetryDecision(cfg.retryOnBadRequest, reason = "bad request: ${error.message}")

            // 4xx / 鉴权失败换后端通常没意义；需要更细粒度时用 policy { retryOnBadRequest = ... }
            else -> RetryDecision(true, reason = error.message)
        }
    }
}
