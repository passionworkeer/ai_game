package com.aiyougame.companion.llm

import com.aiyougame.companion.BuildConfig
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import kotlin.coroutines.resume

/**
 * One lightweight engine per character. Only the HTTP client is shared.
 * This demo sends the prompt and user text to the configured Ollama host.
 * Image input uses the text-only fallback in [LlamaEngine].
 */
class OllamaEngineImpl internal constructor(
    private val client: OkHttpClient,
    baseUrl: String,
    private val model: String,
) : LlamaEngine {
    @Inject
    constructor(@Named("ollama") client: OkHttpClient) :
        this(client, BuildConfig.OLLAMA_URL, BuildConfig.OLLAMA_MODEL)

    private val url = baseUrl.trimEnd('/')
    @Volatile private var initialized = false

    override suspend fun initialize(): Result<Unit> {
        if (initialized) return Result.success(Unit)
        val result = suspendCancellableCoroutine<Result<Unit>> { continuation ->
            val call = client.newCall(Request.Builder().url("$url/api/tags").build())
            call.timeout().timeout(10, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        continuation.resume(
                            if (it.isSuccessful) Result.success(Unit)
                            else Result.failure(IOException("Ollama HTTP ${it.code}"))
                        )
                    }
                }
            })
        }
        initialized = result.isSuccess
        return result
    }

    override fun generateResponse(userMessage: String, systemPrompt: String): Flow<String> = callbackFlow {
        check(initialized) { "OllamaEngine not initialized" }

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userMessage))
        val body = JSONObject()
            .put("model", model)
            .put("stream", true)
            .put("think", false)
            .put("options", JSONObject().put("num_predict", 512))
            .put("messages", messages)
            .toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val call = client.newCall(Request.Builder().url("$url/api/chat").post(body).build())

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                close(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        if (!it.isSuccessful) throw IOException("Ollama HTTP ${it.code}")
                        val payload = it.body ?: throw IOException("Empty Ollama response")
                        val json = payload.contentType()?.subtype == "json"
                        readReply(payload.source(), json) { chunk ->
                            // Only the OkHttp worker waits for slow collectors. No dropped tokens.
                            trySendBlocking(chunk).isSuccess
                        }
                    }
                    close()
                } catch (_: JSONException) {
                    // Parser exceptions may contain the original message. Never log or expose it.
                    close(IOException("Invalid Ollama JSON"))
                } catch (e: IOException) {
                    close(e)
                }
            }
        })
        // Also interrupts a blocking read on disconnect or character switch.
        awaitClose { call.cancel() }
    }

    override fun release() {
        initialized = false
    }
}

private const val MAX_FRAME_BYTES = 1024L * 1024L

/** Ollama streams newline-delimited JSON. Some proxies wrap the same frames in SSE. */
private fun readReply(source: BufferedSource, json: Boolean, emit: (String) -> Boolean) {
    var hasText = false
    while (true) {
        val data = if (json) {
            if (source.request(MAX_FRAME_BYTES + 1)) throw IOException("Ollama response too large")
            source.readUtf8()
        } else {
            val end = source.indexOf('\n'.code.toByte(), 0, MAX_FRAME_BYTES + 1)
            if (end == -1L && source.buffer.size > MAX_FRAME_BYTES) {
                throw IOException("Ollama frame too large")
            }
            val line = source.readUtf8Line()?.trim() ?: throw IOException("Incomplete Ollama reply")
            if (line.isEmpty() || line.startsWith(':') || line.startsWith("event:") ||
                line.startsWith("id:") || line.startsWith("retry:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty()) continue
            payload
        }
        if (data == "[DONE]") break
        val frame = JSONObject(data)
        if (frame.has("error")) throw IOException("Ollama generation failed")
        val content = frame.optJSONObject("message")?.opt("content") as? String
        if (!content.isNullOrEmpty()) {
            if (!emit(content)) return
            hasText = hasText || content.isNotBlank()
        }
        if (frame.optBoolean("done") || (json && !frame.has("done"))) break
        if (json) throw IOException("Incomplete Ollama reply")
    }
    if (!hasText) throw IOException("Empty Ollama reply")
}
