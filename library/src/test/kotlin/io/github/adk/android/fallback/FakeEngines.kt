package io.github.adk.android.fallback

import io.github.adk.android.fallback.api.BackendUnavailableException
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.api.ModelLoadException
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.spi.Availability
import io.github.adk.android.fallback.spi.AvailabilityProbe
import io.github.adk.android.fallback.spi.HttpExecutor
import io.github.adk.android.fallback.spi.LocalLlmEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

class FakeLocalEngine(
    private val id: ModelId,
    private val reply: String = "fake-ok",
    private val failOnLoad: Boolean = false,
    /** 吐出 N 个 chunk 后抛错，用于模拟流中途失败 */
    private val failAfterChunks: Int? = null,
) : LocalLlmEngine {

    var loadCount = 0
        private set

    override suspend fun load(spec: ModelSpec) {
        loadCount++
        if (failOnLoad) throw ModelLoadException(spec.id, "fake load failure")
    }

    override suspend fun generateOnce(request: GenerateRequest): String = reply

    override fun generateStream(request: GenerateRequest): Flow<String> = flow {
        reply.chunked(3).forEachIndexed { index, part ->
            if (failAfterChunks != null && index >= failAfterChunks) {
                throw BackendUnavailableException(id, "fake mid-stream failure")
            }
            emit(part)
        }
    }

    override suspend fun unload() = Unit
}

class FakeAvailability(private val status: Availability) : AvailabilityProbe {
    override suspend fun status(spec: ModelSpec): Availability = status
}

class FakeHttpExecutor(private val fail: Boolean = false) : HttpExecutor {

    override suspend fun executeJson(url: String, headers: Map<String, String>, body: String): String {
        if (fail) throw BackendUnavailableException(ModelId("cloud"), "fake http failure")
        return """{"choices":[{"message":{"content":"cloud-ok"}}]}"""
    }

    override fun executeSse(url: String, headers: Map<String, String>, body: String): Flow<String> = flow {
        if (fail) throw BackendUnavailableException(ModelId("cloud"), "fake http failure")
        emit("""{"choices":[{"delta":{"content":"cloud"},"finish_reason":""}]}""")
        emit("""{"choices":[{"delta":{"content":"-ok"},"finish_reason":"stop"}]}""")
        emit("[DONE]")
    }
}
