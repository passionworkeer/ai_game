package com.aiyougame.companion.speech

import android.content.Context
import android.media.AudioRecord

/** Only JNI builds include offline speech recognition. */
internal fun Context.openMicrophone(): AudioRecord? = null
