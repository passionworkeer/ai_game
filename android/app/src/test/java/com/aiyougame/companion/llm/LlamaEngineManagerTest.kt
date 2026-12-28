package com.aiyougame.companion.llm

import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import javax.inject.Provider

/**
 * Unit tests for LlamaEngineManager — validates engine pool, LRU eviction, and memory safety.
 */
class LlamaEngineManagerTest {

    private lateinit var engineFactory: Provider<LlamaEngine>
    private lateinit var mockEngine1: LlamaEngineImpl
    private lateinit var mockEngine2: LlamaEngineImpl

    @Before
    fun setup() {
        mockEngine1 = mockk(relaxed = true)
        mockEngine2 = mockk(relaxed = true)
        coEvery { mockEngine1.initialize() } returns Result.success(Unit)
        coEvery { mockEngine2.initialize() } returns Result.success(Unit)

        engineFactory = mockk()
        var callCount = 0
        every { engineFactory.get() } answers {
            callCount++
            if (callCount % 2 == 1) mockEngine1 else mockEngine2
        }
    }

    @Test
    fun `getEngine returns engine for character`() = runTest {
        val manager = LlamaEngineManager(engineFactory)

        val engine = manager.getEngine("gu_chen")

        assertNotNull(engine)
        verify { engineFactory.get() }
    }

    @Test
    fun `getEngine returns same engine for same character`() = runTest {
        val manager = LlamaEngineManager(engineFactory)

        val engine1 = manager.getEngine("gu_chen")
        val engine2 = manager.getEngine("gu_chen")

        assertSame(engine1, engine2)
        verify(exactly = 1) { engineFactory.get() }
    }

    @Test
    fun `getEngine creates different engines for different characters`() = runTest {
        val manager = LlamaEngineManager(engineFactory)

        val engine1 = manager.getEngine("gu_chen")
        val engine2 = manager.getEngine("new_char")

        assertNotSame(engine1, engine2)
        assertEquals(2, manager.loadedCount())
    }

    @Test
    fun `requesting a third character releases only the least recently used engine`() = runTest {
        val third = mockk<LlamaEngine>(relaxed = true)
        coEvery { third.initialize() } returns Result.success(Unit)
        every { engineFactory.get() } returnsMany listOf(mockEngine1, mockEngine2, third)
        val manager = LlamaEngineManager(engineFactory)
        manager.getEngine("a")
        manager.getEngine("b")
        manager.getEngine("a")
        manager.getEngine("c")
        assertNull(manager.getLoadedEngine("b"))
        assertSame(mockEngine1, manager.getLoadedEngine("a"))
        assertSame(third, manager.getLoadedEngine("c"))
        verify(exactly = 1) { mockEngine2.release() }
        verify(exactly = 0) { mockEngine1.release() }
    }

    @Test
    fun `initialization failure releases candidate and provides offline fallback`() = runTest {
        coEvery { mockEngine1.initialize() } returns Result.failure(IllegalStateException("offline"))
        val manager = LlamaEngineManager(engineFactory)
        assertTrue(manager.getEngine("a") is MockLlamaEngine)
        verify(exactly = 1) { mockEngine1.release() }
    }

    @Test
    fun `loadedCount returns correct number`() = runTest {
        val manager = LlamaEngineManager(engineFactory)

        manager.getEngine("gu_chen")
        assertEquals(1, manager.loadedCount())

        manager.getEngine("new_char")
        assertEquals(2, manager.loadedCount())
    }

    @Test
    fun `releaseEngine releases specific engine`() = runTest {
        val manager = LlamaEngineManager(engineFactory)

        val engine = manager.getEngine("gu_chen")
        manager.releaseEngine("gu_chen")

        verify { engine.release() }
        assertEquals(0, manager.loadedCount())
    }

    @Test
    fun `releaseAll releases all engines`() = runTest {
        val manager = LlamaEngineManager(engineFactory)

        val engine1 = manager.getEngine("gu_chen")
        val engine2 = manager.getEngine("new_char")

        manager.releaseAll()

        verify { engine1.release() }
        verify { engine2.release() }
        assertEquals(0, manager.loadedCount())
    }

    @Test
    fun `getLoadedEngine returns null for unloaded character`() {
        val manager = LlamaEngineManager(engineFactory)

        assertNull(manager.getLoadedEngine("gu_chen"))
    }

    @Test
    fun `getLoadedEngine returns loaded engine`() = runTest {
        val manager = LlamaEngineManager(engineFactory)

        val engine = manager.getEngine("gu_chen")
        assertSame(engine, manager.getLoadedEngine("gu_chen"))
    }
}
