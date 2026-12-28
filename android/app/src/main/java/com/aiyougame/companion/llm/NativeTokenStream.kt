package com.aiyougame.companion.llm

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal fun requireNativeHandle(pointer: Long): Long {
    check(pointer != 0L) { "本机模型加载失败" }
    return pointer
}

/** A closed channel still delivers every buffered token before completion. */
internal class NativeTokenStream(
    private val capacity: Int,
    private val idleTimeoutMs: Long = 120_000L,
) {
    private val generation = Mutex()

    fun generate(start: (TokenCallback) -> Unit, finish: (TokenCallback) -> Unit): Flow<String> = flow {
        generation.withLock {
            // The native worker can emit a burst before start() returns. Keep
            // at most the requested token budget, independently for each turn.
            val tokens = Channel<String>(capacity)
            val receiver = object : TokenCallback {
                override fun onToken(token: String) {
                    if (tokens.trySend(token).isFailure) {
                        tokens.close(IllegalStateException("本机模型输出超过限制"))
                    }
                }
                override fun onDone(fullText: String) { tokens.close() }
                override fun onError(error: String) { tokens.close(IllegalStateException(error)) }
            }
            try {
                start(receiver)
                while (true) {
                    val result = withTimeoutOrNull(idleTimeoutMs) { tokens.receiveCatching() }
                        ?: error("等待本机模型超时")
                    result.exceptionOrNull()?.let { throw it }
                    emit(result.getOrNull() ?: break)
                }
            } finally {
                tokens.cancel()
                finish(receiver)
            }
        }
    }
}
