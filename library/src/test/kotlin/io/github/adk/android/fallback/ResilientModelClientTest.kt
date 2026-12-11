package io.github.adk.android.fallback

import io.github.adk.android.fallback.api.AllBackendsFailedException
import io.github.adk.android.fallback.api.ChatMessage
import io.github.adk.android.fallback.api.ChunkSignal
import io.github.adk.android.fallback.api.GenerateRequest
import io.github.adk.android.fallback.api.ModelId
import io.github.adk.android.fallback.api.Role
import io.github.adk.android.fallback.config.CloudProtocol
import io.github.adk.android.fallback.config.resilientModelClient
import io.github.adk.android.fallback.spi.Availability
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行为测试骨架（未在本次交付中执行编译/运行）。
 * 全部用 Fake 实现，纯 JVM 可跑，不依赖 Android / ML Kit / LiteRT-LM。
 */
class ResilientModelClientTest {

    private fun request(allowCloud: Boolean = true) = GenerateRequest(
        messages = listOf(ChatMessage(Role.USER, "hi")),
        allowCloud = allowCloud,
    )

    @Test
    fun nanoUnavailable_fallsBackToLiteRt() = runTest {
        val client = resilientModelClient {
            scope = this@runTest
            httpExecutor = FakeHttpExecutor()
            nano(availabilityProbe = FakeAvailability(Availability.UNAVAILABLE)) {
                FakeLocalEngine(ModelId("gemini-nano"), failOnLoad = true)
            }
            litert(id = "litert-main", modelPath = "fake") {
                FakeLocalEngine(ModelId("litert-main"), reply = "local-ok")
            }
            cloud(id = "cloud", protocol = CloudProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://fake", model = "x") { "key" }
            policy { autoRecoverLocal = false }
        }

        val result = client.generate(request())
        assertEquals("litert-main", result.backendId.value)
        assertEquals("local-ok", result.text)
        assertTrue("nano 探测失败 + litert 成功", result.attempts.size == 2)
        client.close()
    }

    @Test
    fun liteRtLoadFails_fallsBackToSmallLocalModel() = runTest {
        val client = resilientModelClient {
            scope = this@runTest
            httpExecutor = FakeHttpExecutor()
            nano(availabilityProbe = FakeAvailability(Availability.UNAVAILABLE)) {
                FakeLocalEngine(ModelId("gemini-nano"), failOnLoad = true)
            }
            litert(id = "litert-main", modelPath = "fake", priority = 10) {
                FakeLocalEngine(ModelId("litert-main"), failOnLoad = true)
            }
            litert(id = "litert-small", modelPath = "fake", priority = 20) {
                FakeLocalEngine(ModelId("litert-small"), reply = "small-ok")
            }
            cloud(id = "cloud", protocol = CloudProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://fake", model = "x") { "key" }
            policy { autoRecoverLocal = false }
        }

        val result = client.generate(request())
        assertEquals("litert-small", result.backendId.value)
        assertEquals("small-ok", result.text)
        client.close()
    }

    @Test
    fun privacyFlag_blocksCloudFallback() = runTest {
        val client = resilientModelClient {
            scope = this@runTest
            httpExecutor = FakeHttpExecutor()
            litert(id = "litert-main", modelPath = "fake") {
                FakeLocalEngine(ModelId("litert-main"), failOnLoad = true)
            }
            cloud(id = "cloud", protocol = CloudProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://fake", model = "x") { "key" }
            policy { autoRecoverLocal = false }
        }

        var threw = false
        try {
            client.generate(request(allowCloud = false))
        } catch (e: AllBackendsFailedException) {
            threw = true
        }
        assertTrue("allowCloud=false 且本地全挂时应直接失败", threw)

        val withCloud = client.generate(request(allowCloud = true))
        assertEquals("cloud", withCloud.backendId.value)
        assertEquals("cloud-ok", withCloud.text)
        client.close()
    }

    @Test
    fun midStreamFailure_emitsRestartSignalAndResumesOnNextBackend() = runTest {
        val client = resilientModelClient {
            scope = this@runTest
            httpExecutor = FakeHttpExecutor()
            litert(id = "litert-main", modelPath = "fake", priority = 10) {
                FakeLocalEngine(ModelId("litert-main"), reply = "partial-text", failAfterChunks = 2)
            }
            litert(id = "litert-small", modelPath = "fake", priority = 20) {
                FakeLocalEngine(ModelId("litert-small"), reply = "small-ok")
            }
            cloud(id = "cloud", protocol = CloudProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://fake", model = "x") { "key" }
            policy {
                autoRecoverLocal = false
                restartStreamOnMidStreamFailure = true
                failFastMidStream = false
            }
        }

        val chunks = client.stream(request()).toList()
        assertTrue(chunks.any { it.signal == ChunkSignal.STREAM_RESTART })
        assertTrue(chunks.any { it.signal == ChunkSignal.DONE })

        val result = client.generate(request())
        assertEquals("litert-small", result.backendId.value)
        assertEquals("small-ok", result.text)
        client.close()
    }
}
