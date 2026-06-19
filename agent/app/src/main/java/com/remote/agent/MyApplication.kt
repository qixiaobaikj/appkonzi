package com.remote.agent

import android.app.Application
import android.content.Intent
import android.content.SharedPreferences
import java.util.UUID

class MyApplication : Application() {

    companion object {
        lateinit var instance: MyApplication
            private set

        const val PREFS_NAME = "remote_agent_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_DEVICE_ID = "device_id"
    }

    lateinit var prefs: SharedPreferences
        private set

    private var screenCaptureResultCode: Int? = null
    private var screenCaptureData: Intent? = null
    private var screenCaptureGranted = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        ensureDeviceId()
    }

    fun getServerUrl(): String {
        return prefs.getString(KEY_SERVER_URL, "") ?: ""
    }

    fun saveServerUrl(url: String) {
        prefs.edit().putString(KEY_SERVER_URL, url).apply()
    }

    fun getDeviceUid(): String {
        return prefs.getString(KEY_DEVICE_ID, "") ?: ""
    }

    private fun ensureDeviceId() {
        if (prefs.getString(KEY_DEVICE_ID, "").isNullOrEmpty()) {
            val newId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, newId).apply()
        }
    }

    fun saveScreenCaptureResult(code: Int, data: Intent?) {
        screenCaptureResultCode = code
        screenCaptureData = data
        screenCaptureGranted = code == android.app.Activity.RESULT_OK && data != null
    }

    fun isScreenCaptureGranted(): Boolean = screenCaptureGranted

    fun getScreenCaptureResultCode(): Int? = screenCaptureResultCode

    fun getScreenCaptureData(): Intent? = screenCaptureData
}
