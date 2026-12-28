package com.aiyougame.companion.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aiyougame.companion.data.prefs.TokenManager
import com.aiyougame.companion.di.IoDispatcher
import com.aiyougame.companion.di.MainDispatcher
import com.aiyougame.companion.llm.LlamaEngine
import com.aiyougame.companion.llm.LlamaEngineManager
import com.aiyougame.companion.llm.MockLlamaEngine
import com.aiyougame.companion.llm.PromptManager
import com.aiyougame.companion.memory.MemoryManager
import com.aiyougame.companion.memory.db.ChatMessageDao
import com.aiyougame.companion.memory.db.ChatMessageEntity
import com.aiyougame.companion.memory.db.UserProfileDao
import com.aiyougame.companion.speech.VoiceRecognitionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject

/** Each character owns a cancellable queue of turns, including the initial history read. */
@HiltViewModel
class ChatViewModel @Inject constructor(
    private val tokenManager: TokenManager,
    private val chatMessageDao: ChatMessageDao,
    private val userProfileDao: UserProfileDao,
    private val llamaEngineManager: LlamaEngineManager,
    private val promptManager: PromptManager,
    private val memoryManager: MemoryManager,
    @JvmField internal val voiceRecognitionManager: VoiceRecognitionManager,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    data class UiState(
        val messages: List<ChatMessageUi> = emptyList(),
        val isLoading: Boolean = false,
        val typingCharacter: String? = null,
        val affectionScore: Int = 0,
        val characterCode: String = "gu_chen",
        val usingMock: Boolean = false,
        val sessionId: Long = 0,
    ) {
        val characterName: String
            get() = when (characterCode) {
                "gu_chen" -> "顾晨"
                "lin_zhixia" -> "林知夏"
                "shen_jin" -> "沈烬"
                else -> characterCode
            }
    }

    sealed class UiEvent {
        data class Error(val message: String) : UiEvent()
    }

    companion object {
        const val MAX_MESSAGE_LENGTH = 1000
    }

    val voiceState = voiceRecognitionManager.state
    private val initialCode = savedStateHandle.get<String>("characterCode")
        ?: tokenManager.getSelectedCharacter() ?: "gu_chen"
    private val _uiState = MutableStateFlow(UiState(characterCode = initialCode))
    val uiState = _uiState.asStateFlow()
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 1)
    val events = _events.asSharedFlow()

    private val turns = Mutex()
    private var session = openSession(initialCode)

    private fun openSession(code: String): CoroutineScope {
        val scope = CoroutineScope(SupervisorJob(viewModelScope.coroutineContext[Job]) + mainDispatcher)
        scope.launch {
            turns.withLock {
                try {
                    val history = chatMessageDao.queryRecentByCharacter(code, 20).first()
                        .asReversed().map {
                            ChatMessageUi(it.msgId.toString(), it.content, it.role == "user", it.timestamp ?: 0L)
                        }
                    val score = userProfileDao.getByCharacter(code)?.affectionLevel ?: 0
                    ensureActive()
                    _uiState.update { it.copy(messages = history + it.messages, affectionScore = score.coerceIn(0, 100)) }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    _events.tryEmit(UiEvent.Error("加载本地聊天记录失败"))
                }
            }
        }
        scope.launch {
            try {
                getEngine(code)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _events.tryEmit(UiEvent.Error("模型初始化失败，发送消息时会重试"))
            }
        }
        return scope
    }

    private suspend fun getEngine(code: String): LlamaEngine {
        val engine = llamaEngineManager.getEngine(code)
        currentCoroutineContext().ensureActive()
        _uiState.update { it.copy(usingMock = engine is MockLlamaEngine) }
        return engine
    }

    fun switchCharacter(characterCode: String) {
        if (characterCode.isBlank() || characterCode == getCurrentCharacterCode()) return
        closeSession()
        voiceRecognitionManager.cancel()
        savedStateHandle["characterCode"] = characterCode
        tokenManager.saveSelectedCharacter(characterCode)
        _uiState.value = UiState(characterCode = characterCode, sessionId = uiState.value.sessionId + 1)
        session = openSession(characterCode)
    }

    fun getCurrentCharacterCode(): String = uiState.value.characterCode

    fun sendMessage(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_MESSAGE_LENGTH) return
        enqueue(trimmed, trimmed) { engine, prompt -> engine.generateResponse(trimmed, prompt) }
    }

    fun sendImageMessage(
        imageRgb: ByteArray,
        width: Int,
        height: Int,
        caption: String = "请描述这张图片",
        sessionId: Long = uiState.value.sessionId,
    ) {
        // A picker may finish after switching away and back to the same character.
        if (sessionId != uiState.value.sessionId) return
        if (width <= 0 || height <= 0 || imageRgb.size % 3 != 0 ||
            imageRgb.size / 3L != width.toLong() * height) return
        val text = caption.trim().ifEmpty { "请描述这张图片" }.take(MAX_MESSAGE_LENGTH)
        enqueue("[图片] $text", text) { engine, prompt ->
            engine.generateResponseWithImage(text, prompt, imageRgb, width, height)
        }
    }

    private fun enqueue(
        displayText: String,
        input: String,
        generate: (LlamaEngine, String) -> Flow<String>,
    ) {
        val code = getCurrentCharacterCode()
        val user = ChatMessageUi(UUID.randomUUID().toString(), displayText, true, System.currentTimeMillis())
        val reply = ChatMessageUi(UUID.randomUUID().toString(), "", false, user.timestamp, isTyping = true)
        _uiState.update { it.copy(messages = it.messages + user + reply, typingCharacter = it.characterName) }

        session.launch {
            turns.withLock {
                var complete = false
                try {
                    val snapshot = memoryManager.buildSnapshot(code)
                    save(user, code)
                    val prompt = withContext(ioDispatcher) {
                        promptManager.buildSystemPrompt(code, uiState.value.affectionScore, snapshot)
                    }
                    val output = StringBuilder()
                    generate(getEngine(code), prompt).collect { chunk ->
                        ensureActive()
                        output.append(chunk)
                        replaceReply(reply, reply.copy(text = output.toString()))
                    }
                    check(output.isNotBlank())
                    val final = reply.copy(text = output.toString(), isTyping = false)
                    save(final, code)
                    ensureActive()
                    replaceReply(reply, final)
                    complete = true
                    val score = memoryManager.updateProfile(input, code)
                    ensureActive()
                    updateAffection(score)
                } catch (error: CancellationException) {
                    // Memory pressure can release an initializing engine without closing the screen.
                    ensureActive()
                    replaceReply(reply, null)
                    _events.tryEmit(UiEvent.Error("模型已释放，请重试"))
                } catch (_: Exception) {
                    ensureActive()
                    if (!complete) replaceReply(reply, null)
                    _events.tryEmit(UiEvent.Error(if (complete) "保存角色记忆失败" else "回复失败，请重试"))
                }
            }
        }
    }

    private suspend fun save(message: ChatMessageUi, code: String) {
        // Room's suspend operations dispatch to its database executor. Only captions are stored.
        chatMessageDao.insert(ChatMessageEntity(
            role = if (message.isFromUser) "user" else "assistant",
            content = message.text,
            timestamp = message.timestamp,
            characterCode = code,
        ))
    }

    /** Update just this turn, even when a later message has already been queued. */
    private fun replaceReply(original: ChatMessageUi, replacement: ChatMessageUi?) {
        _uiState.update { state ->
            val messages = state.messages.mapNotNull { if (it.id == original.id) replacement else it }
            state.copy(messages = messages, typingCharacter = state.characterName.takeIf { messages.any { it.isTyping } })
        }
    }

    fun updateAffection(score: Int) {
        _uiState.update { it.copy(affectionScore = score.coerceIn(0, 100)) }
    }

    internal fun closeSession() {
        session.cancel()
        llamaEngineManager.releaseEngine(getCurrentCharacterCode())
    }

    override fun onCleared() {
        closeSession()
        voiceRecognitionManager.destroy()
        super.onCleared()
    }
}

data class ChatMessageUi(
    val id: String,
    val text: String,
    val isFromUser: Boolean,
    val timestamp: Long,
    val isToolCall: Boolean = false,
    val isTyping: Boolean = false,
)
