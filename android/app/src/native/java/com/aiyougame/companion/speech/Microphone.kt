package com.aiyougame.companion.speech

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat

internal fun Context.openMicrophone(): AudioRecord? {
    val size = AudioRecord.getMinBufferSize(
        AudioRecorder.SAMPLE_RATE, AudioRecorder.CHANNEL_CONFIG, AudioRecorder.AUDIO_FORMAT,
    )
    if (size <= 0) return null

    // Permission may have changed between the UI check and audio acquisition.
    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
        != PackageManager.PERMISSION_GRANTED
    ) return null
    return AudioRecord(
        MediaRecorder.AudioSource.MIC,
        AudioRecorder.SAMPLE_RATE,
        AudioRecorder.CHANNEL_CONFIG,
        AudioRecorder.AUDIO_FORMAT,
        size * 2,
    )
}
