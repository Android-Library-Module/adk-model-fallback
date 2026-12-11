package io.github.adk.android.fallback.api

open class ModelRoutingException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 设备不支持 / 未下载 / API key 缺失 / 熔断打开等「这个后端现在不能用」 */
class BackendUnavailableException(
    val modelId: ModelId,
    message: String,
    cause: Throwable? = null,
) : ModelRoutingException("[${modelId.value}] unavailable: $message", cause)

/** 本地模型加载失败（文件缺失、OOM、NPU 初始化失败等） */
class ModelLoadException(
    val modelId: ModelId,
    message: String,
    cause: Throwable? = null,
) : ModelRoutingException("[${modelId.value}] load failed: $message", cause)

/** 单次尝试超时；由路由层把 TimeoutCancellationException 归一化成它 */
class BackendTimeoutException(
    val modelId: ModelId,
    val timeoutMs: Long,
) : ModelRoutingException("[${modelId.value}] timed out after ${timeoutMs}ms")

/** 所有候选都失败，attempts 保留完整链路便于排障 */
class AllBackendsFailedException(
    val attempts: List<AttemptRecord>,
    message: String,
    cause: Throwable? = null,
) : ModelRoutingException("all backends failed: $message; attempts=${attempts.joinToString { "${it.backendId.value}:${it.ok}" }}", cause)

/** 已吐出部分 token 后失败且不允许重启时抛出，避免脏数据被当成正常结果 */
class MidStreamFailureException(
    val emittedChunks: Int,
    val backendId: ModelId,
    cause: Throwable? = null,
) : ModelRoutingException("[${backendId.value}] failed after $emittedChunks emitted chunks", cause)
