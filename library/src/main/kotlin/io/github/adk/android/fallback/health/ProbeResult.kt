package io.github.adk.android.fallback.health

import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.spi.Availability

enum class HealthState { UNKNOWN, AVAILABLE, DEGRADED, UNAVAILABLE, CIRCUIT_OPEN, DISABLED }

data class ProbeResult(
    val modelId: ModelId,
    val ok: Boolean,
    val availability: Availability,
    val latencyMs: Long,
    val reason: String? = null,
)

data class BackendHealth(
    val state: HealthState,
    val lastProbeMs: Long,
    val consecutiveFailures: Int,
    val p50LatencyMs: Long?,
    val lastError: String?,
)
