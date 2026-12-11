package io.github.adk.android.fallback.observability

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

interface FallbackLogger {
    fun log(priority: Int, tag: String, message: String)
}

/** 默认 println，避免核心模块依赖 android.util.Log；宿主可注入 AndroidLogFallbackLogger */
object PrintFallbackLogger : FallbackLogger {
    override fun log(priority: Int, tag: String, message: String) {
        println("$tag [$priority] $message")
    }
}

class FallbackTelemetry(
    private val logger: FallbackLogger = PrintFallbackLogger,
) {
    companion object {
        const val TAG = "AdkModelFallback"
        const val DEBUG = 3
        const val WARN = 5
        const val ERROR = 6
    }

    private val _events = MutableSharedFlow<FallbackEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<FallbackEvent> = _events.asSharedFlow()

    fun emit(event: FallbackEvent) {
        _events.tryEmit(event)
        val (priority, message) = when (event) {
            is FallbackEvent.HealthProbeFailed -> WARN to "probe failed: ${event.modelId.value} (${event.reason})"
            is FallbackEvent.BackendFallback -> WARN to "fallback ${event.from?.value ?: "start"} -> ${event.to.value} (${event.cause}) req=${event.requestId}"
            is FallbackEvent.StreamRestarted -> WARN to "stream restarted from ${event.from.value}, discarded=${event.discardedChunks} req=${event.requestId}"
            is FallbackEvent.CloudFallbackSuppressed -> WARN to "cloud fallback suppressed by privacy flag req=${event.requestId}"
            is FallbackEvent.RouteRecovered -> DEBUG to "route recovered to ${event.recoveredTo.value}"
            is FallbackEvent.PreferredChanged -> DEBUG to "preferred -> ${event.modelId?.value ?: "auto"}"
            is FallbackEvent.AllBackendsFailed -> ERROR to "all backends failed (${event.attemptCount}): ${event.reason}"
        }
        logger.log(priority, TAG, message)
    }
}
