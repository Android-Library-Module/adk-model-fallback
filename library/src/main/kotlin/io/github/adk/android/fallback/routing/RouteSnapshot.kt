package io.github.adk.android.fallback.routing

import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.health.BackendHealth

/** 供 UI / 埋点观察：谁在干活、是否处于降级态、各后端健康 */
data class RouteState(
    val active: ModelId?,
    val preferredOverride: ModelId?,
    val degraded: Boolean,
    val health: Map<ModelId, BackendHealth>,
    val updatedAt: Long,
)
