package com.aiyougame.companion.speech

import android.util.Log
import com.aiyougame.companion.di.IoDispatcher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/**
 * Manages the voice recognition lifecycle: recording -> transcription -> result.
 *
 * Privacy: all operations are LOCAL. Audio never leaves the device.
 *
 * States:
 * - [Idle] — ready to record
 * - [Recording] — actively recording audio
 * - [Recognizing] — downloading model / transcribing with Whisper
 * - [Done] — transcription complete with result text
 * - [Error] — transcription failed
 */
// Per ViewModel. A destroyed recording scope must not be reused by the next character.
class VoiceRecognitionManager @Inject constructor(
    private val audioRecorder: AudioRecorder,
    private val whisperEngine: WhisperEngine,
    @IoDispatcher io: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        private const val TAG = "VoiceRecognitionManager"
    }

    sealed class State {
        object Idle : State()
        data class Recording(val filePath: String) : State()
        data class Recognizing(val progress: Float = 0f) : State()
        data class Done(val text: String) : State()
        data class Error(val message: String) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Structured scope — cancelled on [destroy()], preventing orphaned coroutines. */
    private val scope = CoroutineScope(io + SupervisorJob())

    private var recordingJob: Deferred<Unit>? = null
    private var recognitionJob: Job? = null

    /**
     * Check if RECORD_AUDIO permission is granted.
     */
    fun hasPermission(): Boolean = audioRecorder.hasPermission()

    /**
     * Start recording audio.
     * @return True if recording started successfully.
     */
    @Synchronized
    fun startRecording(): Boolean {
        if (!scope.isActive || _state.value !is State.Idle) {
            Log.w(TAG, "Cannot start recording, state is not Idle")
            return false
        }

        val filePath = audioRecorder.startRecording()
        if (filePath == null) {
            _state.value = State.Error("无法启动录音，请检查麦克风权限")
            return false
        }

        _state.value = State.Recording(filePath)

        // Start recording coroutine — scoped so it is cancelled on [destroy()]
        recordingJob = scope.async {
            try {
                audioRecorder.recordToFile(filePath) {
                    synchronized(this@VoiceRecognitionManager) {
                        if ((_state.value as? State.Recording)?.filePath == filePath) stopRecording()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                synchronized(this@VoiceRecognitionManager) {
                    if (_state.compareAndSet(State.Recording(filePath), State.Error("录音保存失败"))) {
                        audioRecorder.cancelRecording()
                    }
                }
                throw error
            }
        }

        return true
    }

    /**
     * Stop recording and start transcription.
     */
    @Synchronized
    fun stopRecording() {
        val currentState = _state.value
        if (currentState !is State.Recording) {
            Log.w(TAG, "Not recording, state: $currentState")
            return
        }

        val filePath = currentState.filePath
        // Keep the writer cancellable until the recognizer has finished awaiting it.
        val writer = recordingJob
        if (!audioRecorder.stopRecording(filePath)) {
            writer?.cancel()
            audioRecorder.cancelRecording()
            _state.value = State.Error("录音保存失败")
            return
        }

        _state.value = State.Recognizing()
        recognitionJob = scope.launch {
            try {
                writer?.await()
                ensureActive()
                if (!whisperEngine.isReady()) {
                    whisperEngine.initialize().getOrThrow()
                }
                ensureActive()
                val result = whisperEngine.transcribe(filePath)
                ensureActive()
                val next = result.fold(
                    onSuccess = { State.Done(it) },
                    onFailure = {
                        val message = if (it is NotYetIntegratedException) "语音识别功能正在准备中"
                            else it.message ?: "识别失败，请重试"
                        State.Error(message)
                    }
                )
                synchronized(this@VoiceRecognitionManager) {
                    ensureActive()
                    _state.value = next
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                synchronized(this@VoiceRecognitionManager) {
                    ensureActive()
                    _state.value = State.Error(if (writer?.isCancelled == true) "录音保存失败" else "语音模型初始化失败")
                }
            } finally {
                java.io.File(filePath).delete()
            }
        }
    }

    @Synchronized
    fun cancel() {
        recordingJob?.cancel()
        recordingJob = null
        recognitionJob?.cancel()
        recognitionJob = null
        audioRecorder.cancelRecording()
        _state.value = State.Idle
    }

    @Synchronized
    fun reset() {
        if (_state.value is State.Recording || _state.value is State.Recognizing) cancel()
        else _state.value = State.Idle
    }

    /**
     * Get the last recognized text, or null if not available.
     */
    fun getLastText(): String? {
        return (_state.value as? State.Done)?.text
    }

    /**
     * Destroy the manager, cancelling all pending coroutines.
     * Call this from ViewModel.onCleared() or when the manager is no longer needed.
     */
    @Synchronized
    fun destroy() {
        cancel()
        scope.cancel()
        Log.d(TAG, "destroyed — all coroutines cancelled")
    }
}
