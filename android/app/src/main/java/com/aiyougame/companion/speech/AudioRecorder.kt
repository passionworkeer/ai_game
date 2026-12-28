package com.aiyougame.companion.speech

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import kotlin.concurrent.withLock
import kotlin.coroutines.coroutineContext

/**
 * Audio recorder for voice input.
 *
 * Records audio in WAV format at 16kHz, 16-bit PCM mono
 * which is the required format for Whisper inference.
 *
 * Maximum recording duration: 30 seconds.
 *
 * Privacy: all recording is LOCAL, audio never leaves the device.
 */
class AudioRecorder @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        private const val TAG = "AudioRecorder"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val MAX_DURATION_MS = 30_000L
    }

    private var audioRecord: AudioRecord? = null
    private var recordingFile: File? = null
    private var isRecording = false

    // One lock coordinates non-blocking microphone reads with stop/cancel.
    // File writes, delays and transcription all happen outside this lock.
    private val audioMutex = ReentrantLock()

    /**
     * Check if RECORD_AUDIO permission is granted.
     */
    fun hasPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Start recording audio.
     * Creates a temporary WAV file in the app's cache directory.
     *
     * @return The path to the recording file, or null if recording could not start.
     */
    fun startRecording(): String? = audioMutex.withLock {
        if (isRecording) {
            Log.w(TAG, "Already recording")
            return@withLock null
        }

        try {
            audioRecord = context.openMicrophone() ?: return@withLock null
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord not initialized")
                audioRecord?.release()
                audioRecord = null
                return@withLock null
            }

            val tempFile = File.createTempFile("voice_input_", ".wav", context.cacheDir)
            recordingFile = tempFile
            isRecording = true
            audioRecord?.startRecording()

            tempFile.absolutePath
        } catch (_: Exception) {
            releaseRecorder()
            recordingFile?.delete()
            recordingFile = null
            return@withLock null
        }
    }

    private fun releaseRecorder(): Boolean {
        val record = audioRecord
        audioRecord = null
        isRecording = false
        val stopped = runCatching { record?.stop() }.isSuccess
        val released = runCatching { record?.release() }.isSuccess
        return stopped && released
    }

    /** The writer finalizes its header before the recognition job can read the recording. */
    fun stopRecording(recordingPath: String): Boolean = audioMutex.withLock {
        if (!isRecording || recordingFile?.absolutePath != recordingPath) return@withLock false
        releaseRecorder()
    }

    fun cancelRecording() = audioMutex.withLock {
        releaseRecorder()
        recordingFile?.delete()
        recordingFile = null
    }

    /**
     * Write PCM audio data to a WAV file in a background coroutine.
     * Runs until [stopRecording] is called or [MAX_DURATION_MS] is reached.
     *
     * @param filePath The path to the WAV file.
     * @param onDurationReached Callback when max duration is reached.
     */
    suspend fun recordToFile(
        filePath: String,
        onDurationReached: () -> Unit = {}
    ): Unit = withContext(Dispatchers.IO) {
        val stream = audioMutex.withLock {
            if (recordingFile?.absolutePath != filePath) return@withContext
            if (!isRecording) throw IOException("录音时间过短")
            FileOutputStream(filePath)
        }
        var reachedLimit = false
        stream.use { output ->
            val samples = ShortArray(SAMPLE_RATE / 50) // 20 ms of 16 kHz mono
            val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            val pcm = bytes.asShortBuffer()
            output.write(wavHeader(0))
            var written = 0
            val startedAt = android.os.SystemClock.elapsedRealtime()
            while (coroutineContext.isActive) {
                if (android.os.SystemClock.elapsedRealtime() - startedAt >= MAX_DURATION_MS) {
                    reachedLimit = true
                    break
                }
                val read = audioMutex.withLock {
                    if (!isRecording || recordingFile?.absolutePath != filePath) return@withLock null
                    audioRecord?.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                } ?: break
                if (read < 0) throw IOException("录音读取失败")
                if (read == 0) {
                    delay(10)
                    continue
                }
                pcm.clear()
                pcm.put(samples, 0, read)
                output.write(bytes.array(), 0, read * 2)
                written += read * 2
            }
            if (written == 0) throw IOException("录音时间过短")
            // Reuse the open descriptor. Reopening a path here could recreate
            // a file the user cancelled and deleted in the meantime.
            output.channel.position(0)
            output.write(wavHeader(written))
        }
        if (reachedLimit) withContext(Dispatchers.Main) { onDurationReached() }
    }
}

/** PCM, mono, signed 16-bit samples, little endian. */
internal fun wavHeader(dataSize: Int): ByteArray = ByteBuffer.allocate(44)
    .order(ByteOrder.LITTLE_ENDIAN)
    .put("RIFF".toByteArray())
    .putInt(36 + dataSize)
    .put("WAVEfmt ".toByteArray())
    .putInt(16)
    .putShort(1)
    .putShort(1)
    .putInt(AudioRecorder.SAMPLE_RATE)
    .putInt(AudioRecorder.SAMPLE_RATE * 2)
    .putShort(2)
    .putShort(16)
    .put("data".toByteArray())
    .putInt(dataSize)
    .array()
