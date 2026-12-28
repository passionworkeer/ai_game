package com.aiyougame.companion.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/** Per-character engines, with a hard limit on the number of resident models. */
@Singleton
class LlamaEngineManager @Inject constructor(
    private val engineFactory: Provider<LlamaEngine>,
) {
    private val engines = LinkedHashMap<String, LlamaEngine>(MAX_ENGINES, 0.75f, true)
    private val initialization = Mutex()
    private var initializing: String? = null

    suspend fun getEngine(characterCode: String): LlamaEngine = initialization.withLock {
        val evicted = synchronized(engines) {
            engines[characterCode]?.let { return@withLock it }
            initializing = characterCode
            if (engines.size >= MAX_ENGINES) engines.remove(engines.keys.first()) else null
        }
        evicted?.release()

        // Don't hold the monitor during downloads or HTTP requests. A screen can
        // be closed, or the process can receive a memory warning, during init.
        var engine = engineFactory.get()
        try {
            val result = engine.initialize()
            currentCoroutineContext().ensureActive()
            if (result.isFailure) {
                engine.release()
                engine = MockLlamaEngine()
                engine.initialize().getOrThrow()
            }
            synchronized(engines) {
                if (initializing != characterCode) throw CancellationException("Engine released")
                engines[characterCode] = engine
            }
            engine
        } catch (error: Throwable) {
            engine.release()
            throw error
        } finally {
            synchronized(engines) { initializing = null }
        }
    }

    fun releaseEngine(characterCode: String) {
        synchronized(engines) {
            if (initializing == characterCode) initializing = null
            engines.remove(characterCode)
        }?.release()
    }

    fun releaseAll() {
        val released = synchronized(engines) {
            initializing = null
            engines.values.toList().also { engines.clear() }
        }
        released.forEach { it.release() }
    }

    fun getLoadedEngine(characterCode: String): LlamaEngine? = synchronized(engines) { engines[characterCode] }
    fun loadedCount(): Int = synchronized(engines) { engines.size }

    companion object {
        private const val MAX_ENGINES = 2
    }
}
