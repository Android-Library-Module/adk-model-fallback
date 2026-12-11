package io.github.adk.android.fallback.backends

import io.github.adk.android.fallback.api.BackendUnavailableException
import io.github.adk.android.fallback.api.ChatMessage
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelLoadException
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.api.Role
import io.github.adk.android.fallback.config.HealthConfig
import io.github.adk.android.fallback.config.LocalBackendConfig
import io.github.adk.android.fallback.health.ProbeResult
import io.github.adk.android.fallback.spi.Availability
import io.github.adk.android.fallback.spi.LocalLlmEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * 包装任一 LocalLlmEngine：
 *  - load 懒执行 + 互斥，多 Agent 共享一个实例，不会重复加载 2GB 模型
 *  - load 失败进入冷却，避免每次请求都去撞一次 OOM
 *  - probe 分级：设备能力 -> load -> 可选 warmup 推理 -> TTL 缓存
 */
internal class LocalModelBackend(
    private val cfg: LocalBackendConfig,
    private val healthConfig: HealthConfig,
) : ModelBackend {

    override val spec: ModelSpec get() = cfg.spec

    private val loadMutex = Mutex()
    private val stateMutex = Mutex()

    @Volatile private var engine: LocalLlmEngine? = null
    @Volatile private var lastLoadFailureAt = 0L
    @Volatile private var lastLoadError: String? = null
    @Volatile private var cachedProbe: ProbeResult? = null
    @Volatile private var cachedProbeAt = 0L

    override suspend fun probe(force: Boolean): ProbeResult {
        val started = System.currentTimeMillis()
        if (!force) {
            val cached = cachedProbe
            if (cached != null && started - cachedProbeAt < healthConfig.probeTtlMs) return cached
        }

        val availability = cfg.availabilityProbe?.status(spec) ?: Availability.AVAILABLE
        if (availability == Availability.UNAVAILABLE || availability == Availability.DOWNLOADABLE) {
            return mark(ProbeResult(spec.id, false, availability, System.currentTimeMillis() - started, "feature status=$availability"))
        }

        val cooldownLeft = healthConfig.loadFailureCooldownMs - (started - lastLoadFailureAt)
        if (lastLoadError != null && cooldownLeft > 0) {
            return mark(
                ProbeResult(
                    spec.id, false, Availability.UNAVAILABLE, System.currentTimeMillis() - started,
                    "load cooldown ${cooldownLeft}ms: $lastLoadError",
                ),
            )
        }

        return try {
            withTimeout(healthConfig.probeTimeoutMs) {
                ensureLoaded()
                val warm = cfg.warmupPrompt ?: healthConfig.warmupPrompt
                if (warm != null) {
                    val warmRequest = GenerateRequest(
                        messages = listOf(ChatMessage(Role.USER, warm)),
                        maxOutputTokens = 8,
                    )
                    engine!!.generateOnce(warmRequest)
                }
                mark(ProbeResult(spec.id, true, Availability.AVAILABLE, System.currentTimeMillis() - started))
            }
        } catch (t: TimeoutCancellationException) {
            // 内层 withTimeout 只取消这一次探测，不代表整个请求被取消
            noteLoadFailure(t)
            mark(
                ProbeResult(
                    spec.id, false, Availability.UNAVAILABLE, System.currentTimeMillis() - started,
                    "load timeout ${healthConfig.probeTimeoutMs}ms",
                ),
            )
        } catch (t: CancellationException) {
            throw t // 协程取消，不要吞掉
        } catch (t: Throwable) {
            noteLoadFailure(t)
            mark(ProbeResult(spec.id, false, Availability.UNAVAILABLE, System.currentTimeMillis() - started, t.message ?: t::class.java.simpleName))
        }
    }

    override suspend fun generateOnce(request: GenerateRequest): String {
        val e = ensureLoaded()
        return try {
            e.generateOnce(request)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw BackendUnavailableException(spec.id, "infer failed: ${t.message}", t)
        }
    }

    override fun generateStream(request: GenerateRequest): Flow<String> = flow {
        val e = try {
            ensureLoaded()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw t
        }
        try {
            emitAll(e.generateStream(request))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw BackendUnavailableException(spec.id, "stream failed: ${t.message}", t)
        }
    }

    override suspend fun reload(): Boolean {
        loadMutex.withLock {
            unloadQuietly()
            engine = null
        }
        stateMutex.withLock {
            lastLoadError = null
            lastLoadFailureAt = 0L
            cachedProbe = null
        }
        return probe(force = true).ok
    }

    override suspend fun close() {
        loadMutex.withLock {
            unloadQuietly()
            engine = null
        }
    }

    private suspend fun unloadQuietly() {
        val current = engine ?: return
        try {
            current.unload()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // 卸载失败不应影响后续重建
        }
    }

    private suspend fun ensureLoaded(): LocalLlmEngine {
        engine?.let { return it }
        return loadMutex.withLock {
            engine?.let { return@withLock it }
            val created = try {
                cfg.engineFactory(spec).also { it.load(spec) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                noteLoadFailure(t)
                throw ModelLoadException(spec.id, t.message ?: t::class.java.simpleName, t)
            }
            stateMutex.withLock {
                lastLoadError = null
                lastLoadFailureAt = 0L
            }
            engine = created
            created
        }
    }

    private suspend fun noteLoadFailure(t: Throwable) {
        stateMutex.withLock {
            lastLoadFailureAt = System.currentTimeMillis()
            lastLoadError = t.message ?: t::class.java.simpleName
        }
    }

    private suspend fun mark(result: ProbeResult): ProbeResult {
        stateMutex.withLock {
            cachedProbe = result
            cachedProbeAt = System.currentTimeMillis()
        }
        return result
    }
}
