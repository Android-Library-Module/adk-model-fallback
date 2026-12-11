package io.github.adk.android.fallback.observability

import io.github.adk.android.fallback.api.ModelId

/** 可观测性事件：埋点、日志、UI「已切换到云端」提示都订阅这一条流 */
sealed class FallbackEvent(open val at: Long, open val requestId: String? = null) {

    data class HealthProbeFailed(
        override val at: Long,
        val modelId: ModelId,
        val reason: String?,
        override val requestId: String? = null,
    ) : FallbackEvent(at, requestId)

    data class BackendFallback(
        override val at: Long,
        val from: ModelId?,
        val to: ModelId,
        val cause: String?,
        override val requestId: String,
    ) : FallbackEvent(at, requestId)

    data class StreamRestarted(
        override val at: Long,
        val from: ModelId,
        val discardedChunks: Int,
        override val requestId: String,
    ) : FallbackEvent(at, requestId)

    data class CloudFallbackSuppressed(
        override val at: Long,
        override val requestId: String,
    ) : FallbackEvent(at, requestId)

    data class RouteRecovered(
        override val at: Long,
        val recoveredTo: ModelId,
    ) : FallbackEvent(at, null)

    data class PreferredChanged(
        override val at: Long,
        val modelId: ModelId?,
    ) : FallbackEvent(at, null)

    data class AllBackendsFailed(
        override val at: Long,
        val attemptCount: Int,
        val reason: String?,
        override val requestId: String?,
    ) : FallbackEvent(at, requestId)
}
