package io.github.adk.android.fallback.spi

import io.github.adk.android.fallback.api.BackendUnavailableException
import io.github.adk.android.fallback.api.ModelId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** 可替换的 HTTP 端口：单测注入 FakeHttpExecutor，宿主可换成 Ktor / Cronet */
interface HttpExecutor {
    suspend fun executeJson(url: String, headers: Map<String, String>, body: String): String

    /** 逐个产出 SSE 的 data 负载（已去掉 "data:" 前缀），不做协议解析 */
    fun executeSse(url: String, headers: Map<String, String>, body: String): Flow<String>
}

class OkHttpExecutor(
    baseClient: OkHttpClient? = null,
) : HttpExecutor {

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val client: OkHttpClient = baseClient ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun request(url: String, headers: Map<String, String>, body: String): Request =
        Request.Builder()
            .url(url)
            .post(body.toRequestBody(jsonType))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()

    override suspend fun executeJson(url: String, headers: Map<String, String>, body: String): String =
        withContext(Dispatchers.IO) {
            client.newCall(request(url, headers, body)).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw BackendUnavailableException(
                        ModelId("cloud"),
                        "HTTP ${response.code}: ${text.take(300)}",
                    )
                }
                text
            }
        }

    override fun executeSse(url: String, headers: Map<String, String>, body: String): Flow<String> =
        flow {
            client.newCall(request(url, headers, body)).execute().use { response ->
                if (!response.isSuccessful) {
                    val text = response.body?.string().orEmpty()
                    throw BackendUnavailableException(ModelId("cloud"), "SSE HTTP ${response.code}: ${text.take(300)}")
                }
                val source = response.body?.source()
                    ?: throw BackendUnavailableException(ModelId("cloud"), "empty SSE body")
                var eventData = StringBuilder()
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    when {
                        line.isEmpty() -> {
                            if (eventData.isNotEmpty()) {
                                emit(eventData.toString())
                                eventData = StringBuilder()
                            }
                        }
                        line.startsWith(":") -> Unit // SSE 注释/心跳
                        line.startsWith("data:") -> {
                            if (eventData.isNotEmpty()) eventData.append('\n')
                            eventData.append(line.removePrefix("data:").trim())
                        }
                        else -> Unit // event:/id:/retry: 等，本模块只用 data
                    }
                }
                if (eventData.isNotEmpty()) emit(eventData.toString())
            }
        }.flowOn(Dispatchers.IO)
}
