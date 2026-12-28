package com.aiyougame.companion.llm

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Exercises actual OkHttp request, streaming, completion, and cancellation on loopback. */
class OllamaEngineTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private lateinit var engine: OllamaEngineImpl

    @Before
    fun setup() = runBlocking {
        server.start()
        engine = OllamaEngineImpl(client, server.url("/").toString(), "test-model")
        server.enqueue(MockResponse().setBody("""{"models":[]}"""))
        engine.initialize().getOrThrow()
        assertEquals("/api/tags", server.takeRequest().path)
    }

    @After
    fun teardown() {
        engine.release()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        server.shutdown()
    }

    private fun stream(body: String, type: String = "application/x-ndjson") {
        server.enqueue(MockResponse().setHeader("Content-Type", type).setChunkedBody(body, 13))
    }

    private fun reply() = engine.generateResponse("世界👋", "test prompt")

    @Test
    fun ndjsonDoesNotLoseChunksForSlowReaders() = runBlocking {
        val words = List(180) { "第${it}段👋" }
        stream(words.joinToString("\r\n") { """{"message":{"content":"$it"},"done":false}""" } +
            "\n" + """{"message":{"content":"。"},"done":true}""")
        val chunks = mutableListOf<String>()
        withTimeout(8_000) {
            reply().collect { delay(1); chunks += it }
        }
        assertEquals(words + "。", chunks)
        val request = server.takeRequest()
        assertEquals("/api/chat", request.path)
        val body = JSONObject(request.body.readUtf8())
        assertTrue(body.getBoolean("stream"))
        assertEquals("test-model", body.getString("model"))
        assertEquals("test prompt", body.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertEquals("世界👋", body.getJSONArray("messages").getJSONObject(1).getString("content"))
    }

    @Test
    fun acceptsSseAndStopsAtDone() = runBlocking {
        stream("""
            : heartbeat
            event: message
            data: {"message":{"content":"hello"}}

            data: [DONE]

            data: {"message":{"content":"ignored"}}
        """.trimIndent(), "text/event-stream; charset=utf-8")
        assertEquals(listOf("hello"), withTimeout(3_000) { reply().toList() })
    }

    @Test
    fun handlesOrdinaryJsonWithoutSplittingSurrogatePairs() = runBlocking {
        stream("{\n  \"message\": {\"content\":\"🌏\"}\n}", "application/json")
        assertEquals(listOf("🌏"), withTimeout(3_000) { reply().toList() })
    }

    @Test
    fun reportsHttpApiParsingAndTruncationFailuresWithoutEchoingChat() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("private"))
        stream("""{"error":"private"}""")
        stream("private")
        stream("""{"message":{"content":"private"},"done":false}""")
        stream("""{"done":true}""")
        repeat(5) {
            val error = assertFailsWith<IOException> { withTimeout(3_000) { reply().toList() } }
            assertFalse(error.message.orEmpty().contains("private"))
        }
    }

    @Test
    fun collectorCancellationClosesBlockedHttpRead() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/x-ndjson")
            .setBody("""{"message":{"content":"first"}}""" + "\n")
            .setSocketPolicy(SocketPolicy.KEEP_OPEN)
            .setHeader("Content-Length", "10000"))
        withTimeout(3_000) {
            assertEquals("first", reply().first())
            while (client.dispatcher.runningCallsCount() != 0) delay(5)
        }
        assertEquals("/api/chat", server.takeRequest(1, TimeUnit.SECONDS)?.path)
    }

    @Test
    fun engineMustBeInitializedAndFailedProbeCanBeRetried() = runBlocking {
        engine.release()
        assertFailsWith<IllegalStateException> { reply().toList() }
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(engine.initialize().isFailure)
        server.enqueue(MockResponse().setBody("{}"))
        assertTrue(engine.initialize().isSuccess)
    }
}
