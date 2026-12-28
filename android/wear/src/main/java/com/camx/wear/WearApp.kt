package com.camx.wear

import android.app.Application

class WearApp : Application() {
    lateinit var viewerClient: WearViewerClient
        private set

    override fun onCreate() {
        super.onCreate()
        viewerClient = WearViewerClient(this)
    }
}
