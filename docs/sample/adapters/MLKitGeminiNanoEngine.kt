package sample.adapters

/*
 * 参考实现，不参与 library 模块编译。复制到 app 模块后按你锁定的 AAR 版本对齐。
 *
 * app/build.gradle.kts:
 *   implementation("com.google.mlkit:genai-prompt:1.0.0-beta4")   // 要求 minSdk 26
 *
 * 对齐点（beta API 可能变动）：
 *   1. Generation.getClient() / GenerativeModel 的包名
 *   2. 状态查询方法名与 FeatureStatus 枚举所在包
 *   3. generateContent() 的返回值结构（candidates[0].text）
 */

import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelLoadException
import io.github.adk.android.fallback.api.ModelSpec
import io.github.adk.android.fallback.spi.Availability
import io.github.adk.android.fallback.spi.AvailabilityProbe
import io.github.adk.android.fallback.spi.LocalLlmEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

class MlKitGeminiNanoEngine : LocalLlmEngine {

    private var model: GenerativeModel? = null
    private var currentSpec: ModelSpec? = null

    override suspend fun load(spec: ModelSpec) = withContext(Dispatchers.IO) {
        currentSpec = spec
        try {
            model = Generation.getClient()
        } catch (t: Throwable) {
            throw ModelLoadException(spec.id, "AICore/GenAI client unavailable: ${t.message}", t)
        }
    }

    override suspend fun generateOnce(request: GenerateRequest): String = withContext(Dispatchers.IO) {
        val m = model ?: throw ModelLoadException(
            currentSpec?.id ?: io.github.adk.android.fallback.api.ModelId("gemini-nano"),
            "engine not loaded",
        )
        // 如用 GenerateContentRequest.Builder(TextPart(prompt)).build()，把下面一行换成对应重载即可
        val response = m.generateContent(request.promptText())
        response.candidates.firstOrNull()?.text
            ?: throw IllegalStateException("empty Gemini Nano response")
    }

    /** Prompt API 当前版本若不提供 token 流，就一次性 emit 完整文本，回退逻辑依然可用 */
    override fun generateStream(request: GenerateRequest): Flow<String> = flow {
        emit(generateOnce(request))
    }

    override suspend fun unload() = withContext(Dispatchers.IO) {
        model?.close()
        model = null
        currentSpec = null
    }
}

/**
 * 用字符串解耦 FeatureStatus 枚举，避免 SDK 改包名就编译失败。
 * 用法：MlKitNanoAvailabilityProbe { Generation.getClient().checkStatus().name }
 * （方法名按你锁定的 beta 版本调整）
 */
class MlKitNanoAvailabilityProbe(
    private val queryStatusName: suspend () -> String,
) : AvailabilityProbe {
    override suspend fun status(spec: ModelSpec): Availability =
        when (queryStatusName().uppercase()) {
            "AVAILABLE" -> Availability.AVAILABLE
            "DOWNLOADABLE" -> Availability.DOWNLOADABLE
            "UNAVAILABLE" -> Availability.UNAVAILABLE
            else -> Availability.UNKNOWN
        }
}
