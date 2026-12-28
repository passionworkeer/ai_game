package com.aiyougame.companion.data.prefs

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the JWT token and user identity stored in SharedPreferences.
 * Thread-safe via SharedPreferences editor apply().
 */
@Singleton
class TokenManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveToken(token: String, expiresAt: Long, userId: String) {
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putLong(KEY_EXPIRES_AT, expiresAt)
            .putString(KEY_USER_ID, userId)
            .apply()
    }

    fun getToken(): String? = prefs.getString(KEY_TOKEN, null)

    fun getUserId(): String? = prefs.getString(KEY_USER_ID, null)

    fun getExpiresAt(): Long = prefs.getLong(KEY_EXPIRES_AT, 0)

    fun isLoggedIn(): Boolean {
        val token = getToken()
        val expiresAt = getExpiresAt()
        // NestJS returns Unix seconds. Earlier Android fixtures and cached
        // sessions also use milliseconds. Avoid multiplying untrusted values.
        val nowMs = System.currentTimeMillis()
        val now = if (expiresAt in 1L..9_999_999_999L) nowMs / 1000 else nowMs
        return !token.isNullOrBlank() && now < expiresAt
    }

    fun getDeviceId(): String? = prefs.getString(KEY_DEVICE_ID, null)

    fun saveDeviceId(deviceId: String) {
        prefs.edit().putString(KEY_DEVICE_ID, deviceId).apply()
    }

    fun saveSelectedCharacter(characterCode: String) {
        prefs.edit().putString(KEY_SELECTED_CHARACTER, characterCode).apply()
    }

    fun getSelectedCharacter(): String? = prefs.getString(KEY_SELECTED_CHARACTER, null)

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "auth"
        private const val KEY_TOKEN = "token"
        private const val KEY_EXPIRES_AT = "expiresAt"
        private const val KEY_USER_ID = "userId"
        private const val KEY_DEVICE_ID = "deviceId"
        private const val KEY_SELECTED_CHARACTER = "selectedCharacter"
    }
}
