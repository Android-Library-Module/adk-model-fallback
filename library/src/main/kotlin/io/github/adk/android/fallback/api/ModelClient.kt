package io.github.adk.android.fallback.api

import io.github.adk.android.fallback.observability.FallbackEvent
import io.github.adk.android.fallback.routing.RouteState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Agent 唯一需要依赖的接口。
 *
 * 健康检查、熔断、回退、热切换、自动恢复全部藏在实现里；
 * ADK 的 LlmAgent / 自定义 Agent 只管调用 stream() 或 generate()。
 */
interface ModelClient {

    /** 流式生成；失败自动回退，中途重启会发 STREAM_RESTART 信号 */
    fun stream(request: GenerateRequest): Flow<ModelChunk>

    /** 非流式便捷入口，内部复用同一套回退编排 */
    suspend fun generate(request: GenerateRequest): GenerateResult

    /** 当前路由状态（活跃后端 / 是否降级 / 各后端健康） */
    val routeState: StateFlow<RouteState>

    /** 回退事件流，供日志、埋点、UI 提示订阅 */
    val events: SharedFlow<FallbackEvent>

    /** 手动热切换：指定首选后端；传 null 恢复自动策略 */
    suspend fun setPreferred(modelId: ModelId?)

    /** 模型下载完成、配置变化后失效健康缓存，下一次请求重新探测 */
    suspend fun invalidate(modelId: ModelId? = null)

    /** 重新加载某个本地模型（例如换了新的 .litertlm 文件） */
    suspend fun reload(modelId: ModelId): Boolean

    suspend fun close()
}
