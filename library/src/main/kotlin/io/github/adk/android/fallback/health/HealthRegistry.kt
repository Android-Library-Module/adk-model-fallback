package io.github.adk.android.fallback.health

import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.backends.ModelBackend
import io.github.adk.android.fallback.config.HealthConfig
import io.github.adk.android.fallback.observability.FallbackEvent
import io.github.adk.android.fallback.observability.FallbackTelemetry
import io.github.adk.android.fallback.spi.Availability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 健康状态中枢：
 *  - probe 结果按 TTL 缓存，多个 Agent 并发探测同一后端时合并成一次（inflight 去重）
 *  - 外层再加一道硬超时，防止端侧 SDK 的 status/load 卡死阻塞整条回退链
 *  - 记录 p50 延迟、连续失败，供 FallbackPolicy 动态降权
 */
internal class HealthRegistry(
    private val config: HealthConfig,
    private val breakers: Map<ModelId, CircuitBreaker>,
    private val telemetry: FallbackTelemetry,
    private val scope: CoroutineScope,
) {
    private data class Cached(val result: ProbeResult, val at: Long)

    private data class Stats(
        var consecutiveFailures: Int = 0,
        var lastError: String? = null,
        var lastProbeMs: Long = 0L,
        val latencies: ArrayDeque<Long> = ArrayDeque(16),
    )

    private val mutex = Mutex()
    private val cache = mutableMapOf<ModelId, Cached>()
    private val inflight = mutableMapOf<ModelId, Deferred<ProbeResult>>()
    private val stats = mutableMapOf<ModelId, Stats>()

    suspend fun probe(backend: ModelBackend, force: Boolean = false): ProbeResult {
        val id = backend.spec.id
        val now = System.currentTimeMillis()
        if (!force) {
            mutex.withLock { cache[id] }?.let { cached ->
                if (now - cached.at < config.probeTtlMs) return cached.result
            }
        }

        val breaker = breakers[id] ?: error("missing circuit breaker for ${id.value}")
        if (!breaker.allow()) {
            val result = ProbeResult(id, false, Availability.UNAVAILABLE, 0L, "circuit open")
            mutex.withLock { cache[id] = Cached(result, now) }
            return result
        }

        // 并发去重：同一后端只跑一次 probe
        val deferred = mutex.withLock {
            inflight[id] ?: scope.async {
                try {
                    withTimeoutOrNull(config.probeTimeoutMs + 1_000L) { backend.probe(force) }
                        ?: ProbeResult(id, false, Availability.UNAVAILABLE, config.probeTimeoutMs, "probe hard timeout")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    ProbeResult(id, false, Availability.UNAVAILABLE, 0L, t.message ?: t::class.java.simpleName)
                }
            }.also { inflight[id] = it }
        }

        val result = try {
            deferred.await()
        } finally {
            mutex.withLock { inflight.remove(id) }
        }

        mutex.withLock {
            cache[id] = Cached(result, System.currentTimeMillis())
            stats.getOrPut(id) { Stats() }.lastProbeMs = result.latencyMs
        }
        if (result.ok) {
            breaker.onSuccess()
        } else {
            breaker.onFailure()
            telemetry.emit(FallbackEvent.HealthProbeFailed(System.currentTimeMillis(), id, result.reason))
        }
        return result
    }

    suspend fun recordSuccess(id: ModelId, latencyMs: Long) {
        breaker(id)?.onSuccess()
        mutex.withLock {
            val s = stats.getOrPut(id) { Stats() }
            s.consecutiveFailures = 0
            s.lastError = null
            s.latencies.addLast(latencyMs.coerceAtLeast(1L))
            if (s.latencies.size > 16) s.latencies.removeFirst()
        }
    }

    suspend fun recordFailure(id: ModelId, reason: String?) {
        breaker(id)?.onFailure()
        mutex.withLock {
            val s = stats.getOrPut(id) { Stats() }
            s.consecutiveFailures++
            s.lastError = reason
            cache.remove(id) // 立刻让下一次请求重新探测
        }
    }

    suspend fun invalidate(id: ModelId?) {
        val ids = if (id == null) breakers.keys.toList() else listOf(id)
        mutex.withLock {
            ids.forEach { key ->
                cache.remove(key)
                stats[key]?.let { s ->
                    s.consecutiveFailures = 0
                    s.lastError = null
                }
            }
        }
        ids.forEach { breaker(it)?.reset() }
    }

    suspend fun snapshot(): Map<ModelId, BackendHealth> {
        val out = mutableMapOf<ModelId, BackendHealth>()
        for ((id, breaker) in breakers) {
            val (state, failures, breakerError) = breaker.snapshot()
            val (lastProbe, consecutive, p50, lastError) = mutex.withLock {
                val s = stats[id]
                val sorted = s?.latencies?.toList()?.sorted().orEmpty()
                val median = if (sorted.isEmpty()) null else sorted[sorted.size / 2]
                Tuple4(s?.lastProbeMs ?: 0L, s?.consecutiveFailures ?: 0, median, s?.lastError)
            }
            out[id] = BackendHealth(
                state = when {
                    state == CircuitBreaker.State.OPEN -> HealthState.CIRCUIT_OPEN
                    state == CircuitBreaker.State.HALF_OPEN -> HealthState.DEGRADED
                    consecutive > 0 -> HealthState.DEGRADED
                    lastProbe > 0L -> HealthState.AVAILABLE
                    else -> HealthState.UNKNOWN
                },
                lastProbeMs = lastProbe,
                consecutiveFailures = failures.coerceAtLeast(consecutive),
                p50LatencyMs = p50,
                lastError = lastError ?: breakerError,
            )
        }
        return out
    }

    private fun breaker(id: ModelId) = breakers[id]

    private data class Tuple4(val a: Long, val b: Int, val c: Long?, val d: String?)
}
