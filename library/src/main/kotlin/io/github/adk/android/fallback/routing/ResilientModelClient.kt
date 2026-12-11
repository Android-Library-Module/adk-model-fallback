package io.github.adk.android.fallback.routing

import io.github.adk.android.fallback.api.AllBackendsFailedException
import io.github.adk.android.fallback.api.AttemptRecord
import io.github.adk.android.fallback.api.BackendKind
import io.github.adk.android.fallback.api.BackendTimeoutException
import io.github.adk.android.fallback.api.ChunkSignal
import io.github.adk.android.fallback.api.FinishReason
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.GenerateResult
import io.github.adk.android.fallback.api.ModelChunk
import io.github.adk.android.fallback.api.ModelClient
import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.api.ModelTier
import io.github.adk.android.fallback.backends.ModelBackend
import io.github.adk.android.fallback.config.PolicyConfig
import io.github.adk.android.fallback.device.DeviceSignalProvider
import io.github.adk.android.fallback.health.HealthRegistry
import io.github.adk.android.fallback.observability.FallbackEvent
import io.github.adk.android.fallback.observability.FallbackTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * 对 Agent 透明的编排核心：
 *
 *   rank(动态排序) -> probe(健康/熔断) -> stream(流式执行)
 *     -> 失败判定 -> 回退下一候选
 *     -> 已吐出 token 时发 STREAM_RESTART，从新后端重发完整 prompt
 *
 * 同时维护 routeState、响应热切换，并在降级态下后台探测本地以自动恢复。
 */
internal class ResilientModelClientImpl(
    private val backends: List<ModelBackend>,
    private val policy: FallbackPolicy,
    private val health: HealthRegistry,
    private val signals: DeviceSignalProvider,
    private val telemetry: FallbackTelemetry,
    private val policyConfig: PolicyConfig,
    private val scope: CoroutineScope,
) : ModelClient {

    private val preferred = MutableStateFlow<ModelId?>(null)
    private val _routeState = MutableStateFlow(
        RouteState(null, null, false, emptyMap(), System.currentTimeMillis()),
    )
    override val routeState: StateFlow<RouteState> = _routeState.asStateFlow()
    override val events: SharedFlow<FallbackEvent> get() = telemetry.events

    private val recoverJob: Job? = if (policyConfig.autoRecoverLocal) {
        scope.launch { recoverLoop() }
    } else {
        null
    }

    override fun stream(request: GenerateRequest): Flow<ModelChunk> = flow {
        val report = runWithFallback(request) { chunk -> emit(chunk) }
        emit(
            ModelChunk(
                requestId = request.requestId,
                backendId = report.activeBackend ?: ModelId("none"),
                seq = -1L,
                textDelta = "",
                signal = ChunkSignal.DONE,
                finishReason = FinishReason.STOP,
            ),
        )
    }

    override suspend fun generate(request: GenerateRequest): GenerateResult {
        val sb = StringBuilder()
        val report = runWithFallback(request) { chunk ->
            when (chunk.signal) {
                ChunkSignal.STREAM_RESTART -> sb.clear()
                ChunkSignal.TEXT -> sb.append(chunk.textDelta)
                ChunkSignal.DONE -> Unit
            }
        }
        return GenerateResult(
            requestId = request.requestId,
            backendId = report.activeBackend ?: ModelId("none"),
            text = sb.toString(),
            attempts = report.attempts,
            elapsedMs = report.elapsedMs,
        )
    }

    override suspend fun setPreferred(modelId: ModelId?) {
        preferred.value = modelId
        health.invalidate(modelId)
        telemetry.emit(FallbackEvent.PreferredChanged(now(), modelId))
        updateRoute(active = modelId ?: _routeState.value.active)
    }

    override suspend fun invalidate(modelId: ModelId?) {
        health.invalidate(modelId)
        updateRoute(active = _routeState.value.active)
    }

    override suspend fun reload(modelId: ModelId): Boolean {
        val backend = backends.firstOrNull { it.spec.id == modelId } ?: return false
        val ok = backend.reload()
        health.invalidate(modelId)
        if (ok) {
            updateRoute(active = modelId)
            telemetry.emit(FallbackEvent.RouteRecovered(now(), modelId))
        }
        return ok
    }

    override suspend fun close() {
        recoverJob?.cancel()
        backends.forEach { it.close() }
    }

    // ---------------------------------------------------------------- 回退主循环

    private data class ExecutionReport(
        val attempts: List<AttemptRecord>,
        val activeBackend: ModelId?,
        val elapsedMs: Long,
        val emittedChunks: Int,
    )

    private suspend fun runWithFallback(
        request: GenerateRequest,
        onChunk: suspend (ModelChunk) -> Unit,
    ): ExecutionReport {
        val started = System.currentTimeMillis()
        val deadline = started + policyConfig.requestDeadlineMs
        val attempts = mutableListOf<AttemptRecord>()
        val ranked = policy.rank(
            candidates = backends,
            request = request,
            health = health.snapshot(),
            signals = signals.snapshot(),
            preferred = preferred.value,
        )

        if (ranked.isEmpty()) {
            if (!request.allowCloud && backends.any { it.spec.kind == BackendKind.CLOUD }) {
                telemetry.emit(FallbackEvent.CloudFallbackSuppressed(now(), request.requestId))
            }
            val ex = AllBackendsFailedException(attempts, "no eligible backend: allowCloud=${request.allowCloud}")
            telemetry.emit(FallbackEvent.AllBackendsFailed(now(), 0, ex.message, request.requestId))
            throw ex
        }

        var seq = 0L
        var emitted = 0
        var restartFrom: ModelId? = null
        var switches = 0
        var lastTried: ModelId? = null
        var lastFailureReason: String? = null

        for (backend in ranked) {
            if (switches > policyConfig.maxBackendSwitches) break

            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) {
                attempts += AttemptRecord(backend.spec.id, false, "request deadline exceeded", 0L)
                lastFailureReason = "request deadline exceeded"
                break
            }

            val attemptStart = System.currentTimeMillis()
            val probe = health.probe(backend)
            if (!probe.ok) {
                attempts += AttemptRecord(backend.spec.id, false, "health: ${probe.reason}", System.currentTimeMillis() - attemptStart)
                lastFailureReason = probe.reason
                continue
            }

            if (lastTried != null) {
                telemetry.emit(
                    FallbackEvent.BackendFallback(now(), lastTried, backend.spec.id, lastFailureReason, request.requestId),
                )
            }
            lastTried = backend.spec.id

            var failure: Throwable? = null
            try {
                withTimeout(remaining) {
                    backend.generateStream(request).collect { delta ->
                        if (delta.isNotEmpty()) {
                            onChunk(
                                ModelChunk(
                                    requestId = request.requestId,
                                    backendId = backend.spec.id,
                                    seq = seq++,
                                    textDelta = delta,
                                    signal = ChunkSignal.TEXT,
                                    restartedFrom = restartFrom,
                                ),
                            )
                            emitted++
                        }
                    }
                }
            } catch (t: TimeoutCancellationException) {
                failure = BackendTimeoutException(backend.spec.id, remaining)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failure = t
            }

            val elapsed = System.currentTimeMillis() - attemptStart
            if (failure == null) {
                health.recordSuccess(backend.spec.id, elapsed)
                attempts += AttemptRecord(backend.spec.id, true, null, elapsed)
                updateRoute(active = backend.spec.id)
                return ExecutionReport(attempts, backend.spec.id, System.currentTimeMillis() - started, emitted)
            }

            health.recordFailure(backend.spec.id, failure.message)
            attempts += AttemptRecord(backend.spec.id, false, failure.message, elapsed)
            switches++
            lastFailureReason = failure.message

            val decision = policy.shouldRetryAfter(failure, emitted, request)
            if (!decision.retry) {
                val ex = AllBackendsFailedException(attempts, decision.reason ?: "retry rejected", failure)
                telemetry.emit(FallbackEvent.AllBackendsFailed(now(), attempts.size, ex.message, request.requestId))
                throw ex
            }

            if (decision.restartStream) {
                onChunk(
                    ModelChunk(
                        requestId = request.requestId,
                        backendId = backend.spec.id,
                        seq = seq++,
                        textDelta = "",
                        signal = ChunkSignal.STREAM_RESTART,
                        discardedChunks = emitted,
                        restartedFrom = restartFrom,
                    ),
                )
                telemetry.emit(FallbackEvent.StreamRestarted(now(), backend.spec.id, emitted, request.requestId))
                emitted = 0
                restartFrom = backend.spec.id
            }
        }

        val ex = AllBackendsFailedException(attempts, lastFailureReason ?: "candidates exhausted")
        telemetry.emit(FallbackEvent.AllBackendsFailed(now(), attempts.size, ex.message, request.requestId))
        throw ex
    }

    // ---------------------------------------------------------------- 状态 / 恢复

    private suspend fun updateRoute(active: ModelId?) {
        val spec = backends.firstOrNull { it.spec.id == active }?.spec
        val degraded = spec?.let { it.kind == BackendKind.CLOUD || it.tier == ModelTier.SMALL } ?: false
        _routeState.value = RouteState(
            active = active,
            preferredOverride = preferred.value,
            degraded = degraded,
            health = health.snapshot(),
            updatedAt = now(),
        )
    }

    /** 降级到云端/小模型后，周期性探测最高优先级本地后端，恢复即切回（不覆盖人工指定） */
    private suspend fun recoverLoop() {
        while (true) {
            delay(policyConfig.recoverProbeIntervalMs)
            if (preferred.value != null) continue
            if (!_routeState.value.degraded) continue
            val candidate = backends
                .filter { it.spec.kind != BackendKind.CLOUD }
                .minByOrNull { it.spec.priority } ?: continue
            if (health.probe(candidate, force = true).ok) {
                updateRoute(active = candidate.spec.id)
                telemetry.emit(FallbackEvent.RouteRecovered(now(), candidate.spec.id))
            }
        }
    }

    private fun now(): Long = System.currentTimeMillis()
}
