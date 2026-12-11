package io.github.adk.android.fallback.spi

import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelSpec
import kotlinx.coroutines.flow.Flow

/**
 * 端侧引擎端口。核心模块不引用 ML Kit / LiteRT-LM / MediaPipe 的任何类，
 * 宿主按自己锁定的 SDK 版本实现这个接口（见 sample/adapters）。
 *
 * 生命周期：load() -> generateOnce()/generateStream() -> unload()
 * 实现方约定：
 *  - load() 必须幂等且可重入保护由 LocalModelBackend 负责；
 *  - 加载失败抛 Exception 即可，路由层会把失败归一化为 ModelLoadException；
 *  - generateStream() 应逐 token/逐段 emit，便于中途失败检测；
 *  - 不支持流式时，允许只 emit 一次完整文本。
 */
interface LocalLlmEngine {
    suspend fun load(spec: ModelSpec)
    suspend fun generateOnce(request: GenerateRequest): String
    fun generateStream(request: GenerateRequest): Flow<String>
    suspend fun unload()
}

/** 引擎工厂：通常用闭包捕获 Context / modelPath / SDK options */
typealias EngineFactory = (ModelSpec) -> LocalLlmEngine
