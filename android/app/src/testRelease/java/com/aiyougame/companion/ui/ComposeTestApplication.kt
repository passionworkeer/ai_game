package com.aiyougame.companion.ui

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import org.robolectric.Shadows.shadowOf

/** Provide the Compose rule host only to Robolectric. The release manifest
 * must never expose a test activity. Debug instrumentation uses ui-test-manifest.
 */
class ComposeTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val host = ActivityInfo().apply {
            name = ComponentActivity::class.java.name
            packageName = this@ComposeTestApplication.packageName
            applicationInfo = this@ComposeTestApplication.applicationInfo
        }
        shadowOf(packageManager).addOrUpdateActivity(host)
    }
}
