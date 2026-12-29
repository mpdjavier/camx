package com.camx.app

import android.app.Application
import com.camx.app.capture.LocalPreviewBridge

class CamXApp : Application() {
    lateinit var settingsStore: SettingsStore
        private set

    val streamStateStore = StreamStateStore()
    val localPreviewBridge = LocalPreviewBridge()

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
    }
}
