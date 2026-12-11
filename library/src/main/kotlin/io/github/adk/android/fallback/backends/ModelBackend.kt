package io.github.adk.android.fallback.backends

import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.health.ProbeResult
import kotlinx.coroutines.flow.Flow

/** 路由层看到的内部后端端口；所有实现都要能被 probe / reload / close */
internal interface ModelBackend {
    val spec: ModelSpec

    /** force=true 时跳过自身缓存，用于模型下载完成后的主动复检 */
    suspend fun probe(force: Boolean = false): ProbeResult

    suspend fun generateOnce(request: GenerateRequest): String
    fun generateStream(request: GenerateRequest): Flow<String>

    suspend fun reload(): Boolean
    suspend fun close()
}
