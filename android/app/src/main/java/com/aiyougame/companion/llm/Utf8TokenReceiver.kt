package com.aiyougame.companion.llm

import java.nio.ByteBuffer
import java.nio.CharBuffer

/** mtmd_input_text takes a C string, unlike length-delimited text tokens. */
internal fun encodeMediaPrompt(prompt: String): ByteArray {
    require('\u0000' !in prompt) { "图片提示词不能包含空字符" }
    return "<__media__>\n$prompt".encodeToByteArray()
}

/**
 * llama.cpp can split a code point across tokens. Each native worker owns
 * one receiver. Keep only incomplete UTF-8 bytes for the next token.
 */
internal class Utf8TokenReceiver(private val callback: TokenCallback) {
    private val decoder = Charsets.UTF_8.newDecoder()
    private val fullText = StringBuilder()
    private var pending = byteArrayOf()
    private var closed = false

    fun onToken(bytes: ByteArray) {
        if (closed) return
        val input = ByteBuffer.wrap(if (pending.isEmpty()) bytes else pending + bytes)
        val text = CharBuffer.allocate(input.remaining())
        val result = decoder.decode(input, text, false)
        if (result.isError || result.isOverflow) {
            onError("本机模型输出不是有效的 UTF-8 文本")
            return
        }
        pending = ByteArray(input.remaining()).also { input.get(it) }
        text.flip()
        if (text.hasRemaining()) {
            val token = text.toString()
            fullText.append(token)
            callback.onToken(token)
        }
    }

    fun onDone() {
        if (closed) return
        if (pending.isNotEmpty()) {
            onError("本机模型输出的最后一个字符不完整")
            return
        }
        closed = true
        callback.onDone(fullText.toString())
    }

    fun onError(error: String) {
        if (closed) return
        closed = true
        callback.onError(error)
    }
}
