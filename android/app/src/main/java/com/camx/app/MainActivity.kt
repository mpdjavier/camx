package com.camx.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.camx.app.ui.CamXScreen
import com.camx.app.ui.CamXTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as CamXApp
        setContent {
            CamXTheme {
                CamXScreen(
                    settingsStore = app.settingsStore,
                    stateStore = app.streamStateStore,
                    previewBridge = app.localPreviewBridge,
                )
            }
        }
    }
}
