package io.github.adk.android.fallback.config

import io.github.adk.android.fallback.api.BackendKind
import io.github.adk.android.fallback.api.ModelClient
import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.api.ModelTier
import io.github.adk.android.fallback.backends.CloudApiBackend
import io.github.adk.android.fallback.backends.LocalModelBackend
import io.github.adk.android.fallback.backends.ModelBackend
import io.github.adk.android.fallback.device.DeviceSignalProvider
import io.github.adk.android.fallback.device.HealthyDeviceSignals
import io.github.adk.android.fallback.health.CircuitBreaker
import io.github.adk.android.fallback.health.HealthRegistry
import io.github.adk.android.fallback.observability.FallbackLogger
import io.github.adk.android.fallback.observability.FallbackTelemetry
import io.github.adk.android.fallback.observability.PrintFallbackLogger
import io.github.adk.android.fallback.routing.DefaultFallbackPolicy
import io.github.adk.android.fallback.routing.FallbackPolicy
import io.github.adk.android.fallback.routing.ResilientModelClientImpl
import io.github.adk.android.fallback.spi.AvailabilityProbe
import io.github.adk.android.fallback.spi.EngineFactory
import io.github.adk.android.fallback.spi.HttpExecutor
import io.github.adk.android.fallback.spi.OkHttpExecutor
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** 顶层 DSL 入口 */
fun resilientModelClient(block: ResilientModelBuilder.() -> Unit): ModelClient =
    ResilientModelBuilder().apply(block).build()

class ResilientModelBuilder {

    private val localConfigs = mutableListOf<LocalBackendConfig>()
    private val cloudConfigs = mutableListOf<CloudEndpointConfig>()
    private var policyConfig = PolicyConfig()
    private var healthConfig = HealthConfig()

    /** 建议传入 CoroutineScope(SupervisorJob() + Dispatchers.Default)；默认库内自建 */
    var scope: CoroutineScope? = null
    var deviceSignals: DeviceSignalProvider = HealthyDeviceSignals
    var httpExecutor: HttpExecutor = OkHttpExecutor()
    var logger: FallbackLogger = PrintFallbackLogger
    /** 完全自定义排序/重试时注入（内部实现细节，不对外暴露 FallbackPolicy 类型） */
    internal var fallbackPolicy: FallbackPolicy? = null

    // ---------------------------------------------------------------- 后端声明

    fun nano(
        id: String = "gemini-nano",
        displayName: String = "Gemini Nano (on-device)",
        priority: Int = 0,
        maxContextTokens: Int = 4096,
        warmupPrompt: String? = null,
        availabilityProbe: AvailabilityProbe? = null,
        engineFactory: EngineFactory,
    ) {
        val spec = ModelSpec(
            id = ModelId(id),
            kind = BackendKind.GEMINI_NANO,
            displayName = displayName,
            tier = ModelTier.PRIMARY,
            priority = priority,
            maxContextTokens = maxContextTokens,
            tags = mapOf("provider" to "mlkit-genai"),
        )
        localConfigs += LocalBackendConfig(spec, engineFactory, availabilityProbe, warmupPrompt)
    }

    fun litert(
        id: String,
        modelPath: String,
        tier: ModelTier = ModelTier.PRIMARY,
        priority: Int = 10,
        displayName: String = id,
        maxContextTokens: Int = 4096,
        supportsStreaming: Boolean = true,
        warmupPrompt: String? = null,
        availabilityProbe: AvailabilityProbe? = null,
        engineFactory: EngineFactory,
    ) {
        val spec = ModelSpec(
            id = ModelId(id),
            kind = BackendKind.LITERT_LM,
            displayName = displayName,
            tier = tier,
            priority = priority,
            maxContextTokens = maxContextTokens,
            supportsStreaming = supportsStreaming,
            tags = mapOf("modelPath" to modelPath),
        )
        localConfigs += LocalBackendConfig(spec, engineFactory, availabilityProbe, warmupPrompt)
    }

    fun cloud(
        id: String,
        protocol: CloudProtocol,
        baseUrl: String,
        model: String,
        priority: Int = 900,
        displayName: String = id,
        extraHeaders: Map<String, String> = emptyMap(),
        probeWithWarmup: Boolean = false,
        apiKeyProvider: () -> String?,
    ) {
        val spec = ModelSpec(
            id = ModelId(id),
            kind = BackendKind.CLOUD,
            displayName = displayName,
            tier = ModelTier.CLOUD,
            priority = priority,
            requiresNetwork = true,
        )
        cloudConfigs += CloudEndpointConfig(
            spec = spec,
            protocol = protocol,
            baseUrl = baseUrl,
            remoteModel = model,
            apiKeyProvider = apiKeyProvider,
            extraHeaders = extraHeaders,
            probeWithWarmup = probeWithWarmup,
        )
    }

    // ---------------------------------------------------------------- 策略配置

    fun policy(block: PolicyDsl.() -> Unit) {
        policyConfig = PolicyDsl(policyConfig).apply(block).build()
    }

    fun health(block: HealthDsl.() -> Unit) {
        healthConfig = HealthDsl(healthConfig).apply(block).build()
    }

    fun build(): ModelClient {
        val actualScope = scope ?: CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineName("adk-model-fallback"),
        )
        val telemetry = FallbackTelemetry(logger)

        val locals: List<ModelBackend> = localConfigs.map { LocalModelBackend(it, healthConfig) }
        val clouds: List<ModelBackend> = cloudConfigs.map { CloudApiBackend(it, httpExecutor) }
        val all = locals + clouds
        require(all.isNotEmpty()) { "至少配置一个后端（nano / litert / cloud）" }

        val breakers = all.associate {
            it.spec.id to CircuitBreaker(healthConfig.failureThreshold, healthConfig.cooldownMs)
        }
        val registry = HealthRegistry(healthConfig, breakers, telemetry, actualScope)
        val effectivePolicy = fallbackPolicy ?: DefaultFallbackPolicy(policyConfig)

        return ResilientModelClientImpl(
            backends = all,
            policy = effectivePolicy,
            health = registry,
            signals = deviceSignals,
            telemetry = telemetry,
            policyConfig = policyConfig,
            scope = actualScope,
        )
    }
}

class PolicyDsl(private var config: PolicyConfig) {
    var maxBackendSwitches: Int
        get() = config.maxBackendSwitches
        set(value) { config = config.copy(maxBackendSwitches = value) }
    var requestDeadlineMs: Long
        get() = config.requestDeadlineMs
        set(value) { config = config.copy(requestDeadlineMs = value) }
    var restartStreamOnMidStreamFailure: Boolean
        get() = config.restartStreamOnMidStreamFailure
        set(value) { config = config.copy(restartStreamOnMidStreamFailure = value) }
    var failFastMidStream: Boolean
        get() = config.failFastMidStream
        set(value) { config = config.copy(failFastMidStream = value) }
    var retryOnBadRequest: Boolean
        get() = config.retryOnBadRequest
        set(value) { config = config.copy(retryOnBadRequest = value) }
    var autoRecoverLocal: Boolean
        get() = config.autoRecoverLocal
        set(value) { config = config.copy(autoRecoverLocal = value) }
    var recoverProbeIntervalMs: Long
        get() = config.recoverProbeIntervalMs
        set(value) { config = config.copy(recoverProbeIntervalMs = value) }
    var constrainedDevicePenalty: Int
        get() = config.constrainedDevicePenalty
        set(value) { config = config.copy(constrainedDevicePenalty = value) }
    var offlineCloudPenalty: Int
        get() = config.offlineCloudPenalty
        set(value) { config = config.copy(offlineCloudPenalty = value) }
    var circuitOpenPenalty: Int
        get() = config.circuitOpenPenalty
        set(value) { config = config.copy(circuitOpenPenalty = value) }

    internal fun build(): PolicyConfig = config
}

class HealthDsl(private var config: HealthConfig) {
    var probeTimeoutMs: Long
        get() = config.probeTimeoutMs
        set(value) { config = config.copy(probeTimeoutMs = value) }
    var probeTtlMs: Long
        get() = config.probeTtlMs
        set(value) { config = config.copy(probeTtlMs = value) }
    var loadFailureCooldownMs: Long
        get() = config.loadFailureCooldownMs
        set(value) { config = config.copy(loadFailureCooldownMs = value) }
    var failureThreshold: Int
        get() = config.failureThreshold
        set(value) { config = config.copy(failureThreshold = value) }
    var cooldownMs: Long
        get() = config.cooldownMs
        set(value) { config = config.copy(cooldownMs = value) }
    var warmupPrompt: String?
        get() = config.warmupPrompt
        set(value) { config = config.copy(warmupPrompt = value) }

    internal fun build(): HealthConfig = config
}
