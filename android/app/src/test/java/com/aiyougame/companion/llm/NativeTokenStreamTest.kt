package com.aiyougame.companion.llm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NativeTokenStreamTest {
    @Test fun zeroNativeHandleCannotReportSuccessfulInitialization() {
        assertFailsWith<IllegalStateException> { requireNativeHandle(0) }
        assertEquals(1L, requireNativeHandle(1))
    }

    @Test fun completionDrainsTheEntireBurstAndAllowsTheNextTurn() = runTest {
        val bridge = NativeTokenStream(256)
        val expected = List(256) { "piece-$it" }
        var finished = 0
        val first = bridge.generate({ callback ->
            expected.forEach(callback::onToken)
            callback.onDone(expected.joinToString(""))
        }, { finished++ })
        assertEquals(expected, first.toList())
        assertEquals(listOf("next"), bridge.generate({
            it.onToken("next")
            it.onDone("next")
        }, { finished++ }).toList())
        assertEquals(2, finished)
    }

    @Test fun failureEmitsBufferedTextAndReleasesTheGenerationLock() = runTest {
        val bridge = NativeTokenStream(4)
        val received = mutableListOf<String>()
        val error = assertFailsWith<IllegalStateException> {
            bridge.generate({
                it.onToken("partial")
                it.onError("fixture")
            }, {}).toList(received)
        }
        assertEquals("fixture", error.message)
        assertEquals(listOf("partial"), received)
        assertTrue(bridge.generate({ it.onDone("") }, {}).toList().isEmpty())
    }

    @Test fun cancelledWorkersCannotDeliverTokensIntoTheNextTurn() = runTest {
        val bridge = NativeTokenStream(4)
        val receiver = CompletableDeferred<TokenCallback>()
        var cleaned = false
        val first = launch { bridge.generate({ receiver.complete(it) }, { cleaned = true }).collect() }
        val old = receiver.await()
        val second = async {
            bridge.generate({
                old.onToken("late")
                old.onDone("late")
                it.onToken("current")
                it.onDone("current")
            }, {}).toList()
        }
        runCurrent()
        assertFalse(second.isCompleted)
        first.cancelAndJoin()
        assertTrue(cleaned)
        assertEquals(listOf("current"), second.await())
    }

    @Test fun jniByteFragmentsPreserveChineseEmojiEmbeddedNulAndLongTokens() = runTest {
        val expected = "前段\u0000你好🌙" + "末".repeat(300)
        val result = NativeTokenStream(32).generate({ callback ->
            val receiver = Utf8TokenReceiver(callback)
            val bytes = expected.encodeToByteArray()
            for (index in 0 until 16) receiver.onToken(byteArrayOf(bytes[index]))
            receiver.onToken(bytes.copyOfRange(16, bytes.size))
            receiver.onDone()
            receiver.onToken("late".encodeToByteArray())
        }, {}).toList().joinToString("")
        assertEquals(expected, result)
    }

    @Test fun imagePromptRejectsEmbeddedNulInsteadOfSilentlyDroppingFollowingText() {
        assertFailsWith<IllegalArgumentException> { encodeMediaPrompt("前\u0000后") }
        assertEquals("<__media__>\n早上好🌙", encodeMediaPrompt("早上好🌙").decodeToString())
    }

    @Test fun damagedOrTruncatedUtf8DoesNotCompleteAsAValidReply() = runTest {
        for (piece in listOf(byteArrayOf(0xE4.toByte()), byteArrayOf(0xFF.toByte()))) {
            assertFailsWith<IllegalStateException> {
                NativeTokenStream(4).generate({ callback ->
                    val receiver = Utf8TokenReceiver(callback)
                    receiver.onToken(piece)
                    receiver.onDone()
                }, {}).toList()
            }
        }
    }

    @Test fun silentWorkerTimesOutAndReleasesTheTurn() = runTest {
        val bridge = NativeTokenStream(4, idleTimeoutMs = 100)
        var cleaned = false
        assertFailsWith<IllegalStateException> { bridge.generate({}, { cleaned = true }).collect() }
        assertTrue(cleaned)
        assertEquals(emptyList(), bridge.generate({ it.onDone("") }, {}).toList())
    }
}
