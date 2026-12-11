# 本模块通过 SPI 由宿主注入端侧引擎，不做反射调用，无需额外 keep。
# 对外 api 包建议保留，便于宿主与 ADK 桥接层稳定引用。
-keep class io.github.adk.android.fallback.api.** { *; }
-keep class io.github.adk.android.fallback.observability.FallbackEvent { *; }
-keep class io.github.adk.android.fallback.observability.FallbackEvent$* { *; }

# 若宿主把 EngineFactory / AvailabilityProbe 以 lambda 形式注入并被 R8 全量混淆，
# 请确保 lambda 捕获的自定义 Engine 类不被移除。
