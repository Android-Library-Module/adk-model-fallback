# adk-model-fallback

Android 库模块：给端侧 Agent 提供 **本地模型热切换与自动回退**，且对 Agent 逻辑完全透明。

解决的问题：ADK 支持选择模型，但「Gemini Nano 不可用 / LiteRT 模型加载失败 → 自动降级到更小的本地模型或云端 API」这套健康检查、熔断、恢复策略需要自己搭。本模块把它做成一个 `ModelClient`，Agent 侧只依赖这一个接口。

```
Agent ──▶ ModelClient ──▶ [ Gemini Nano │ LiteRT-LM 主模型 │ LiteRT-LM 小模型 │ 云端 API ]
                ▲                │
                └── 健康探针 / 熔断 / 回退 / 恢复 ──┘
```

## 设计原则

- **端口-适配器**：核心不依赖 ML Kit / LiteRT-LM / MediaPipe / ADK 的任何类，只依赖 Kotlin 协程 + OkHttp。端侧 SDK 版本由宿主通过 `LocalLlmEngine` 注入，SDK 升级不改路由层。
- **对 Agent 透明**：`stream()` / `generate()` 返回统一 `ModelChunk` / `GenerateResult`；降级、重启、恢复都发生在实现内部。
- **不静默拼接**：本地模型吐了一半后失败，先发 `STREAM_RESTART` 信号让上层清空前缀，再从新后端重发完整 prompt；绝不把两个后端的输出拼成一段「看起来正常」的结果。
- **隐私可控**：单次请求 `allowCloud = false` 时彻底剔除云端候选，本地全挂就失败。
- **能降级也能切回来**：降级到云端/小模型后，后台周期性探测最高优先级本地后端，恢复自动切回；也支持 `setPreferred()` 手动热切换。

## 仓库结构

```
adk-model-fallback/
├── .github/workflows/android-ci.yml    # GitHub Actions：assembleRelease + 单测 + 示例 App 打包
├── settings.gradle.kts
├── build.gradle.kts                    # AGP 8.7.3 / Kotlin 2.0.21
├── gradle.properties
├── library/                            # 库模块本体（唯一参与发布的模块）
│   ├── build.gradle.kts                # compileSdk 35 / minSdk 26
│   ├── consumer-rules.pro / proguard-rules.pro
│   ├── src/main/AndroidManifest.xml    # INTERNET / ACCESS_NETWORK_STATE
│   ├── src/main/kotlin/io/github/adk/android/fallback/
│   │   ├── api/           # ModelClient / ModelTypes / Errors —— Agent 只需要看这里
│   │   ├── spi/           # LocalLlmEngine / AvailabilityProbe / HttpExecutor —— 宿主注入端口
│   │   ├── backends/      # LocalModelBackend / CloudApiBackend / ModelBackend
│   │   ├── health/        # CircuitBreaker / HealthRegistry / ProbeResult
│   │   ├── routing/       # FallbackPolicy / ResilientModelClient / RouteState
│   │   ├── config/        # 配置数据类 + resilientModelClient {} DSL
│   │   ├── observability/ # FallbackEvent / FallbackTelemetry
│   │   └── device/        # Android 设备信号（内存/电量/温度/网络）
│   └── src/test/kotlin/…  # 纯 JVM 行为测试（Fake 引擎，无 Android 依赖）
├── sample/                             # 可直接编译运行的演示 App（Fake 引擎，无真实 SDK）
└── docs/sample/                        # 参考适配器（不参与编译，按你锁定的 AAR 版本对齐）
    ├── QuickStart.kt
    └── adapters/
        ├── MLKitGeminiNanoEngine.kt
        ├── LiteRtLmEngine.kt
        └── AdkModelBridge.kt
```

> 包名 `io.github.adk.android.fallback` 是示例命名空间，非 ADK 官方包；接入前按需全局替换。

## 构建与验证

本地：

```bash
gradle :library:assembleRelease :library:testDebugUnitTest :sample:assembleDebug
```

CI（GitHub Actions，`.github/workflows/android-ci.yml`）在 `push` / `pull_request` 上跑同一组任务：

1. Temurin JDK 17 + Gradle 8.9 + Android SDK 35（`platforms;android-35`、`build-tools;35.0.0`）
2. `:library:assembleRelease` —— 库能真实编译并产出 AAR
3. `:library:testDebugUnitTest` —— 4 个行为测试（降级 / 小模型兜底 / 隐私开关 / 流中重启）
4. `:sample:assembleDebug` —— 公共 API 与示例 App 的可用性
5. `:library:lintRelease` —— 非阻断，仅产出报告
6. 上传 AAR、APK、测试与 lint 报告作为 artifact

## 接入步骤

1. 根 `build.gradle.kts` 声明插件版本（示例）：

```kotlin
plugins {
    id("com.android.library") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}
```

2. `settings.gradle.kts` 加 `include(":adk-model-fallback")`，把 `library/` 目录复制进工程。

3. `app/build.gradle.kts` 添加依赖与端侧 SDK（版本按你锁定的为准）：

```kotlin
dependencies {
    implementation(project(":adk-model-fallback"))
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta4")          // Gemini Nano，minSdk 26
    implementation("com.google.mediapipe:tasks-genai:0.10.35")           // 过渡期 .task 模型
    // 或迁移 LiteRT-LM：implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.1")
}
```

4. 复制 `docs/sample/adapters/` 到 app 模块，按实际 SDK 版本对齐其中标注的 TODO 点。

5. 构造 client 并交给 Agent（见 `docs/sample/QuickStart.kt`）：

```kotlin
val client = resilientModelClient {
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    nano(availabilityProbe = MlKitNanoAvailabilityProbe { /* 状态名 */ }) { MlKitGeminiNanoEngine() }
    litert("gemma-e2b", modelPath, priority = 10) { spec ->
        MediaPipeLlmInferenceEngine(ctx, spec.tags.getValue("modelPath"))
    }
    litert("gemma-tiny", tinyPath, tier = ModelTier.SMALL, priority = 20) { spec ->
        MediaPipeLlmInferenceEngine(ctx, spec.tags.getValue("modelPath"))
    }
    cloud("cloud-openai", CloudProtocol.OPENAI_CHAT_COMPLETIONS, "https://api.openai.com/v1", "gpt-4o-mini") { apiKey() }
    policy { maxBackendSwitches = 3; autoRecoverLocal = true }
    health { probeTimeoutMs = 1_500; failureThreshold = 2 }
}
```

## 回退流程（一次请求内）

1. `DefaultFallbackPolicy.rank()`：静态优先级 + 人工 `setPreferred` + 熔断状态 / p50 延迟 / 设备信号动态降权；`allowCloud=false` 时剔除云端。
2. `HealthRegistry.probe()`：TTL 缓存、并发探测合并、硬超时、熔断（连续失败 → OPEN → 冷却 → HALF_OPEN 单探测）。
3. 本地后端 `probe()` 分级：`AvailabilityProbe`（设备能力）→ 懒加载 `LocalLlmEngine.load()` → 可选 warmup 推理；load 失败进入冷却，避免反复撞 OOM。
4. 流式执行失败 → `shouldRetryAfter()` 判定 → 换下一个候选，并发出 `BackendFallback` 事件。
5. 若已吐出 chunk：发 `STREAM_RESTART`（带 `discardedChunks`），`generate()` 内部会清空已累积文本，新后端重发完整 prompt。
6. 全部失败抛 `AllBackendsFailedException`，`attempts` 保留完整链路。

`maxBackendSwitches = 3` 表示最多 4 次尝试；`requestDeadlineMs` 是整条链的硬截止时间。

## 热切换 / 恢复 API

| 调用 | 作用 |
|---|---|
| `setPreferred(id)` | 运行时指定首选后端；`null` 恢复自动策略 |
| `invalidate(id?)` | 模型下载完成 / 配置变化后清健康缓存与熔断 |
| `reload(id)` | 卸载并重新加载本地模型（换了新的 `.litertlm`） |
| `routeState` | `StateFlow<RouteState>`：活跃后端、是否降级、各后端健康 |
| `events` | `SharedFlow<FallbackEvent>`：埋点 / Logcat / UI 提示 |

`routeState` 与 `events` 都可直接接 `AndroidLogFallbackLogger` 或你自己的埋点。

## 云端协议

`CloudApiBackend` 内置三种报文，按 `CloudProtocol` 切换：

- `OPENAI_CHAT_COMPLETIONS`（含 OpenAI-compatible 网关）
- `GEMINI_GENERATE_CONTENT`（`:streamGenerateContent?alt=sse`）
- `ANTHROPIC_MESSAGES`

均支持非流式与 SSE 流式；`probeWithWarmup = false` 时探活只校验凭据，不产生计费请求。`HttpExecutor` 可替换成 Cronet / Ktor / 公司网关。`toolsJson` 目前按各协议的 `tools` 字段直接透传；ADK function calling 的结构若与协议不一致，需要在桥接层做一次转换。

## ADK 桥接

见 `docs/sample/adapters/AdkModelBridge.kt`。不同 ADK 版本（Kotlin/KMP、Java、各 integrations）的模型抽象签名不一致，模板里留了三处对齐点：继承的 `BaseLlm`、ADK `LlmRequest → GenerateRequest`、`ModelChunk → LlmResponse`。接好后 Agent 里没有任何 `if (nanoAvailable)` 分支。

## 版本现状与参考

- ML Kit GenAI Prompt API：`com.google.mlkit:genai-prompt`，`Generation.getClient()` / `GenerativeModel` / `FeatureStatus`（AVAILABLE / DOWNLOADABLE / UNAVAILABLE），要求 API 26+，实例用完后 `close()`。beta 与正式版签名有差异，按锁定版本对齐。
- LiteRT-LM Kotlin SDK：`com.google.ai.edge.litertlm:litertlm-android` 目前为 0.x（<1.0），API 可能变动；MediaPipe LLM Inference（`com.google.mediapipe:tasks-genai`）已标记 deprecated 并建议迁移。
- Firebase AI Logic 有实验性 hybrid inference（`PREFER_ON_DEVICE`），若只需「端/云二选一」可直接评估它；本模块面向「多级本地模型 + 多云端 + 自定义策略 + 可观测」的场景。

## 已知边界

- `docs/sample/adapters/` 是参考实现、**不参与编译**；具体 SDK 类名/方法需按你锁定的 AAR 版本对齐（文件内已标 TODO）。
- 核心模块的 `AndroidDeviceSignalProvider` 需要 `ACCESS_NETWORK_STATE`；缺权限时按「无网络」处理，云端候选降权但仍可用。
- `scope` 建议用 `SupervisorJob() + Dispatchers.Default`；`LocalLlmEngine.load()` 内部请自行 `withContext(Dispatchers.IO)`，底层是 C++ 绑定，可能耗时数秒。
- 云端 SSE 解析做了简化（只处理 `data:` 行与常见终止事件）；生产环境建议补 `event:` 类型、`[DONE]` 之外的异常帧与重试。
- `ModelSpec.maxContextTokens` 目前只做元数据传递，未做 prompt 截断；超长输入需要宿主侧处理。`FallbackPolicy` 是内部实现细节（引用内部后端端口），定制策略请用 `policy { ... }` DSL；要替换排序算法需 fork 路由层。
- Gemini Nano 由系统 AICore 托管，不能手动打包模型文件；`DOWNLOADABLE` 状态本模块按「暂不可用」处理，下载完成广播里调 `invalidate()` + `reload()` 即可切回。
- 本仓库的 `sample/` 用 Fake 引擎演示完整降级链路，因此 CI 能在无端侧 SDK、无网络凭据的环境下真实跑通；真实引擎的编译需要你把 `docs/sample/adapters/` 放进带对应 AAR 的 app 模块。

## License

MIT，见 `LICENSE`。