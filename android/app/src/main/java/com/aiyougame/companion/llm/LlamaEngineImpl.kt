package com.aiyougame.companion.llm

import android.content.Context
import android.util.Log
import com.aiyougame.companion.engine.ModelDownloader
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** One native handle per character. The manager owns fallback and eviction. */
class LlamaEngineImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val modelDownloader: ModelDownloader,
) : LlamaEngine {

    companion object {
        private const val TAG = "LlamaEngineImpl"
        // Text model (GGUF)
        private const val MODEL_FILE = "Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q4_K_P.gguf"
        private const val MODEL_URL = "https://cdn.aiyougame.com/models/$MODEL_FILE"
        private const val MODEL_SHA256 = "aa866c1e514468f3d0f33971679d63c11b7c9c47acddd1cc5785fc467e52c21d"

        // Multimodal projector (GGUF) for vision
        private const val MMPROJ_FILE = "mmproj-Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-f16.gguf"
        private const val MMPROJ_URL = "https://cdn.aiyougame.com/models/$MMPROJ_FILE"
        private const val MMPROJ_SHA256 = "628b7e999f89beef70b32396ae84f59c096e867747d7901f0134064ff672e290"
        private const val MAX_TOKENS = 256
    }

    @Volatile private var nativePtr: Long = 0L
    private val streams = NativeTokenStream(MAX_TOKENS)
    private var active: TokenCallback? = null

    override suspend fun initialize(): Result<Unit> = withContext(Dispatchers.IO) {
        if (nativePtr != 0L) return@withContext Result.success(Unit)
        try {
            System.loadLibrary("llama_jni")
            if (!modelDownloader.isFileReady(MODEL_FILE, MODEL_SHA256)) {
                modelDownloader.download(MODEL_URL, MODEL_SHA256, MODEL_FILE).getOrThrow()
            }
            if (!modelDownloader.isFileReady(MMPROJ_FILE, MMPROJ_SHA256)) {
                modelDownloader.download(MMPROJ_URL, MMPROJ_SHA256, MMPROJ_FILE).getOrThrow()
            }
            val model = modelDownloader.getFilePath(MODEL_FILE)
            val projector = modelDownloader.getFilePath(MMPROJ_FILE)
            synchronized(this@LlamaEngineImpl) {
                if (nativePtr == 0L) nativePtr = requireNativeHandle(nativeInitEngine(model, projector))
            }
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: LinkageError) {
            Result.failure(error)
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    override fun generateResponse(userMessage: String, systemPrompt: String): Flow<String> =
        generate(userMessage, systemPrompt) { ptr, prompt, callback ->
            nativeGenerateStream(ptr, prompt.encodeToByteArray(), MAX_TOKENS, Utf8TokenReceiver(callback))
        }

    override fun generateResponseWithImage(
        userMessage: String,
        systemPrompt: String,
        rgbImage: ByteArray,
        width: Int,
        height: Int,
    ): Flow<String> = generate(userMessage, systemPrompt) { ptr, prompt, callback ->
        require(width > 0 && height > 0 && rgbImage.size % 3 == 0 &&
            width.toLong() * height == rgbImage.size / 3L)
        nativeGenerateStreamWithMedia(
            ptr, encodeMediaPrompt(prompt), rgbImage, width, height,
            MAX_TOKENS, Utf8TokenReceiver(callback),
        )
    }

    private fun generate(
        user: String,
        system: String,
        start: (Long, String, TokenCallback) -> Unit,
    ): Flow<String> = streams.generate(
        start = { callback ->
            synchronized(this) {
                val ptr = requireNativeHandle(nativePtr)
                val template = nativeGetChatTemplate(ptr)
                val prompt = if (template.isEmpty()) "$system\n\nUser: $user\nAssistant:"
                    else applyTemplate(template, system, user)
                active = callback
                start(ptr, prompt, callback)
            }
        },
        finish = { callback ->
            synchronized(this) {
                if (active === callback) {
                    active = null
                    if (nativePtr != 0L) nativeAbort(nativePtr)
                }
            }
        },
    ).flowOn(Dispatchers.IO)

    private fun applyTemplate(tpl: String, sys: String, user: String): String {
        return try {
            when {
                tpl.contains("Gemma") || tpl.contains("gemma") ->
                    "<start_of_turn>model\n$sys\n$user<end_of_turn>\n<start_of_turn>model\n"
                tpl.contains("messages") -> tpl
                    .replace("{{ messages[0].role }}","system").replace("{{ messages[0].content }}",sys)
                    .replace("{{ messages[1].role }}","user").replace("{{ messages[1].content }}",user)
                    .replace("{{ BosToken }}","").replace("{{ eos_token }}","")
                    .replace("{% for message in messages %}","")
                    .replace("{% endfor %}","")
                    .replace("{{ message.content }}","")
                else -> "$sys\n\nUser: $user\nAssistant:"
            }
        } catch (e: Exception) { Log.w(TAG,"tpl apply failed",e); "$sys\n\nUser: $user\nAssistant:" }
    }

    @Synchronized
    override fun release() {
        val ptr = nativePtr
        nativePtr = 0L
        active?.onError("本机模型已释放")
        active = null
        if (ptr != 0L) nativeFree(ptr)
    }

    // JNI (implemented in llama_jni.cpp)
    private external fun nativeInitEngine(modelPath: String, mmprojPath: String): Long
    private external fun nativeFree(ptr: Long)
    private external fun nativeGetChatTemplate(ptr: Long): String
    private external fun nativeGenerateStream(ptr: Long, prompt: ByteArray, maxTokens: Int, callback: Utf8TokenReceiver)
    private external fun nativeGenerateStreamWithMedia(ptr: Long, prompt: ByteArray, rgb: ByteArray, width: Int, height: Int, maxTokens: Int, callback: Utf8TokenReceiver)
    private external fun nativeAbort(ptr: Long)
}
