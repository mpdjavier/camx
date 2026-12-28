package com.camx.app

import android.app.Application

class CamXApp : Application() {
    lateinit var settingsStore: SettingsStore
        private set

    val streamStateStore = StreamStateStore()

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
    }
}
