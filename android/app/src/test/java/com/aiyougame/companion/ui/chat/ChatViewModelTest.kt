package com.aiyougame.companion.ui.chat

import com.aiyougame.companion.data.prefs.TokenManager
import com.aiyougame.companion.memory.db.ChatMessageEntity
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import com.aiyougame.companion.llm.LlamaEngineImpl
import com.aiyougame.companion.llm.LlamaEngineManager
import com.aiyougame.companion.llm.PromptManager
import com.aiyougame.companion.memory.MemoryManager
import com.aiyougame.companion.memory.db.ChatMessageDao
import com.aiyougame.companion.memory.db.UserProfileDao
import androidx.lifecycle.SavedStateHandle
import io.mockk.*
import io.mockk.coVerify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.Before
import org.junit.After
import kotlin.test.*

/**
 * Tests for ChatViewModel — verifies message state machine, multi-character support,
 * and P0-A5-1: onCleared() releases engine.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {

    private lateinit var tokenManager: TokenManager
    private lateinit var chatMessageDao: ChatMessageDao
    private lateinit var userProfileDao: UserProfileDao
    private lateinit var llamaEngineManager: LlamaEngineManager
    private lateinit var mockEngine: LlamaEngineImpl
    private lateinit var promptManager: PromptManager
    private lateinit var memoryManager: MemoryManager
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var voiceRecognitionManager: com.aiyougame.companion.speech.VoiceRecognitionManager

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        tokenManager = mockk(relaxed = true)
        every { tokenManager.getSelectedCharacter() } returns null
        chatMessageDao = mockk()
        userProfileDao = mockk()
        every { chatMessageDao.queryRecentByCharacter(any(), any()) } returns flowOf(emptyList())
        coEvery { chatMessageDao.insert(any()) } returns 1L
        coEvery { userProfileDao.getByCharacter(any()) } returns null
        coEvery { userProfileDao.insertOrUpdate(any()) } returns Unit

        // Mock the engine that LlamaEngineManager returns
        mockEngine = mockk(relaxed = true)
        coEvery { mockEngine.initialize() } returns Result.success(Unit)
        every { mockEngine.generateResponse(any(), any()) } answers {
            flow { emit("收到啦～谢谢你跟我说这些") }
        }
        every { mockEngine.release() } returns Unit

        // Mock LlamaEngineManager to return our mock engine
        llamaEngineManager = mockk(relaxed = true)
        coEvery { llamaEngineManager.getEngine(any()) } coAnswers { mockEngine }

        promptManager = mockk(relaxed = true)
        memoryManager = mockk(relaxed = true)
        coEvery { memoryManager.buildSnapshot(any()) } returns MemoryManager.MemorySnapshot(
            recentContext = "（暂无对话历史）",
            userProfile = "（暂无用户画像）",
            keyEvents = "（暂无关键事件）",
        )
        every { promptManager.buildSystemPrompt(any(), any(), any()) } returns "Mock System Prompt"

        savedStateHandle = mockk(relaxed = true)
        every { savedStateHandle.get<String>(any()) } returns null

        voiceRecognitionManager = mockk(relaxed = true)
    }

    // Construct only after each test installs its initial history and engine.
    // runTest can process scheduled setup work before entering the test body.
    private val viewModel by lazy {
        ChatViewModel(
            tokenManager,
            chatMessageDao,
            userProfileDao,
            llamaEngineManager,
            promptManager,
            memoryManager,
            voiceRecognitionManager,
            testDispatcher,
            testDispatcher,
            savedStateHandle,
        )
    }

    @After
    fun teardown() {
        Dispatchers.resetMain()
    }

    // ── P0-A5-1: onCleared releases engine ──────────────────────────────────────

    @Test
    fun `onCleared releases the current engine`() = runTest {
        // Trigger engine acquisition by sending a message
        viewModel.sendMessage("Test")
        advanceUntilIdle()

        // Clear the ViewModel (triggers onCleared)
        viewModel.closeSession()
        advanceUntilIdle()

        verify(exactly = 1) { llamaEngineManager.releaseEngine("gu_chen") }
    }

    @Test
    fun `history remains ordered before two queued turns and the second reply never replaces the first`() = runTest {
        val historyReady = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        every { chatMessageDao.queryRecentByCharacter("gu_chen", 20) } returns flow {
            historyReady.await()
            emit(listOf(
                ChatMessageEntity(msgId = 2, role = "assistant", content = "old reply", timestamp = 2),
                ChatMessageEntity(msgId = 1, role = "user", content = "old", timestamp = 1),
            ))
        }
        every { mockEngine.generateResponse(any(), any()) } answers {
            val question = firstArg<String>()
            flow {
                emit(question)
                if (question == "one") finishFirst.await()
                emit(" reply")
            }
        }
        viewModel.sendMessage("one")
        viewModel.sendMessage("two")
        runCurrent()
        assertEquals(listOf("one", "", "two", ""), viewModel.uiState.value.messages.map { it.text })
        coVerify(exactly = 0) { chatMessageDao.insert(any()) }
        historyReady.complete(Unit)
        runCurrent()
        assertEquals(listOf("old", "old reply", "one", "one", "two", ""), viewModel.uiState.value.messages.map { it.text })
        assertTrue(viewModel.uiState.value.messages[3].isTyping)
        finishFirst.complete(Unit)
        advanceUntilIdle()
        val messages = viewModel.uiState.value.messages
        assertEquals(listOf("old", "old reply", "one", "one reply", "two", "two reply"), messages.map { it.text })
        assertEquals(6, messages.distinctBy { it.id }.size)
        assertFalse(messages.any { it.isTyping })
        coVerifyOrder {
            chatMessageDao.insert(match { it.content == "one" })
            chatMessageDao.insert(match { it.content == "one reply" })
            chatMessageDao.insert(match { it.content == "two" })
            chatMessageDao.insert(match { it.content == "two reply" })
        }
    }

    @Test
    fun `large photos are sampled before allocating a pixel buffer`() {
        assertEquals(1, imageSampleSize(512, 300))
        assertEquals(2, imageSampleSize(513, 200))
        assertEquals(4, imageSampleSize(500, 1537))
        assertEquals(8, imageSampleSize(4000, 3000))
        assertEquals(4194304, imageSampleSize(Int.MAX_VALUE, 1))
        assertFailsWith<IllegalArgumentException> { imageSampleSize(-1, 0) }
    }

    @Test
    fun `a delayed image callback cannot send into a reopened session`() = runTest {
        val firstSession = viewModel.uiState.value.sessionId
        viewModel.switchCharacter("shen_jin")
        viewModel.switchCharacter("gu_chen")
        viewModel.sendImageMessage(ByteArray(3), 1, 1, "old draft", firstSession)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.messages.isEmpty())
        coVerify(exactly = 0) { chatMessageDao.insert(any()) }
        verify(exactly = 2) { voiceRecognitionManager.cancel() }
    }

    @Test
    fun `switching characters cancels streaming and pending turns without cross writing`() = runTest {
        every { mockEngine.generateResponse(any(), any()) } returns flow {
            emit("partial")
            awaitCancellation()
        }
        viewModel.sendMessage("first")
        viewModel.sendMessage("queued")
        runCurrent()
        viewModel.switchCharacter("shen_jin")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.messages.isEmpty())
        assertEquals("沈烬", viewModel.uiState.value.characterName)
        assertNull(viewModel.uiState.value.typingCharacter)
        coVerify(exactly = 1) { chatMessageDao.insert(match { it.content == "first" && it.characterCode == "gu_chen" }) }
        coVerify(exactly = 0) { chatMessageDao.insert(match { it.role == "assistant" || it.characterCode == "shen_jin" }) }
        coVerify(exactly = 0) { memoryManager.updateProfile(any(), any()) }
        verify { savedStateHandle.set("characterCode", "shen_jin") }
    }

    @Test
    fun `stream failure removes the partial reply and next turn recovers`() = runTest {
        every { mockEngine.generateResponse("first", any()) } returns flow {
            emit("incomplete")
            throw java.io.IOException("offline")
        }
        every { mockEngine.generateResponse("second", any()) } returns flowOf("ok")
        viewModel.sendMessage("first")
        viewModel.sendMessage("second")
        advanceUntilIdle()
        assertEquals(listOf("first", "second", "ok"), viewModel.uiState.value.messages.map { it.text })
        assertNull(viewModel.uiState.value.typingCharacter)
        coVerify(exactly = 1) { chatMessageDao.insert(match { it.role == "assistant" && it.content == "ok" }) }
        coVerify(exactly = 0) { chatMessageDao.insert(match { it.content == "incomplete" }) }
        coVerify(exactly = 0) { memoryManager.updateProfile("first", any()) }
    }

    @Test
    fun `image shares turn handling and persists only its caption`() = runTest {
        every { mockEngine.generateResponseWithImage(any(), any(), any(), any(), any()) } returns flowOf("ok")
        viewModel.sendImageMessage(byteArrayOf(0, 0, 0), 1, 1, "photo")
        viewModel.sendImageMessage(ByteArray(0), 65536, 65536, "overflow")
        advanceUntilIdle()
        assertEquals(listOf("[图片] photo", "ok"), viewModel.uiState.value.messages.map { it.text })
        coVerify(exactly = 1) { chatMessageDao.insert(match { it.role == "user" && it.content == "[图片] photo" }) }
    }

    // ── Message validation ────────────────────────────────────────────────────────

    @Test
    fun `sendMessage should append user message to list`() = runTest {
        viewModel.sendMessage("你好，顾晨")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.messages.any { it.text == "你好，顾晨" && it.isFromUser })
    }

    @Test
    fun `sendMessage should reject empty message`() = runTest {
        val initialCount = viewModel.uiState.value.messages.size
        viewModel.sendMessage("")
        advanceUntilIdle()

        assertEquals(initialCount, viewModel.uiState.value.messages.size)
    }

    @Test
    fun `sendMessage should reject blank message`() = runTest {
        val initialCount = viewModel.uiState.value.messages.size
        viewModel.sendMessage("   ")
        advanceUntilIdle()

        assertEquals(initialCount, viewModel.uiState.value.messages.size)
    }

    @Test
    fun `sendMessage should reject message exceeding MAX_LENGTH`() = runTest {
        val longMessage = "a".repeat(ChatViewModel.MAX_MESSAGE_LENGTH + 1)
        val initialCount = viewModel.uiState.value.messages.size
        viewModel.sendMessage(longMessage)
        advanceUntilIdle()

        assertEquals(initialCount, viewModel.uiState.value.messages.size)
    }

    @Test
    fun `sendMessage should accept message at exactly MAX_LENGTH`() = runTest {
        val exactMessage = "a".repeat(ChatViewModel.MAX_MESSAGE_LENGTH)
        viewModel.sendMessage(exactMessage)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.messages.any { it.text == exactMessage && it.isFromUser })
    }

    @Test
    fun `sendMessage trims whitespace from valid message`() = runTest {
        viewModel.sendMessage("  消息  ")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.messages.any { it.text == "消息" && it.isFromUser })
    }

    @Test
    fun `messages have unique IDs`() = runTest {
        viewModel.sendMessage("First")
        viewModel.sendMessage("Second")
        advanceUntilIdle()

        val messages = viewModel.uiState.value.messages.filter { it.isFromUser }
        val ids = messages.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
    }

    // ── State machine ───────────────────────────────────────────────────────────

    @Test
    fun `sendMessage sets typingCharacter then clears it after response`() = runTest {
        viewModel.sendMessage("你好")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertNull(state.typingCharacter, "typingCharacter should be null after response completes")
        assertTrue(state.messages.any { !it.isFromUser }, "Should have at least one AI response")
    }

    @Test
    fun `updateAffection should clamp score to valid range`() = runTest {
        viewModel.updateAffection(150)
        assertEquals(100, viewModel.uiState.value.affectionScore)

        viewModel.updateAffection(-10)
        assertEquals(0, viewModel.uiState.value.affectionScore)
    }

    @Test
    fun `updateAffection should accept valid score`() = runTest {
        viewModel.updateAffection(75)
        assertEquals(75, viewModel.uiState.value.affectionScore)
    }

    // ── Multi-character support ──────────────────────────────────────────────────

    @Test
    fun `default characterCode is gu_chen`() = runTest {
        assertEquals("gu_chen", viewModel.getCurrentCharacterCode())
        assertEquals("gu_chen", viewModel.uiState.value.characterCode)
    }

    @Test
    fun `switchCharacter clears messages and reloads`() = runTest {
        viewModel.sendMessage("First message")
        advanceUntilIdle()

        viewModel.switchCharacter("new_char")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("new_char", state.characterCode)
        assertEquals("new_char", viewModel.getCurrentCharacterCode())
        verify { chatMessageDao.queryRecentByCharacter("new_char", 20) }
    }

    @Test
    fun `switchCharacter to same character does nothing`() = runTest {
        val initialCharCode = viewModel.getCurrentCharacterCode()
        viewModel.switchCharacter(initialCharCode)
        advanceUntilIdle()
        verify(exactly = 0) { voiceRecognitionManager.cancel() }
        // Should not reload since it's the same character
        verify(exactly = 1) { chatMessageDao.queryRecentByCharacter(initialCharCode, 20) }
    }

    @Test
    fun `switchCharacter gets new engine for different character`() = runTest {
        viewModel.switchCharacter("other_char")
        advanceUntilIdle()

        coVerify { llamaEngineManager.getEngine("other_char") }
    }
}
