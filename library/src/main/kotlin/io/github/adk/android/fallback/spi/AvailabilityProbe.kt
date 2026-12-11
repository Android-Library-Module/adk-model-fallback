package io.github.adk.android.fallback.spi

import io.github.adk.android.fallback.api.ModelSpec

/**
 * 对接 ML Kit GenAI 的 FeatureStatus 一类能力查询。
 * 不提供时默认视为 AVAILABLE，由 load() 自己决定成败。
 */
enum class Availability { AVAILABLE, DOWNLOADABLE, UNAVAILABLE, UNKNOWN }

interface AvailabilityProbe {
    suspend fun status(spec: ModelSpec): Availability
}
