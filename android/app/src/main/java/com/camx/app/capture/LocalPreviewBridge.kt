package com.camx.app.capture

import androidx.camera.core.Preview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Puente entre la UI (PreviewView en MainActivity) y [CameraPipeline] (servicio)
 * para el visor local de cámara, que está desactivado por defecto.
 *
 * La UI solo registra un [Preview.SurfaceProvider] cuando el visor está activado
 * y la Activity está en primer plano; si se desactiva o la app pasa a segundo
 * plano, el pipeline desvincula el caso de uso Preview.
 *
 * Se usa desde el hilo principal.
 */
class LocalPreviewBridge {

    private val listeners = CopyOnWriteArraySet<(Preview.SurfaceProvider?) -> Unit>()
    private val _previewError = MutableStateFlow<String?>(null)
    val previewError: StateFlow<String?> = _previewError.asStateFlow()

    private var surfaceProvider: Preview.SurfaceProvider? = null

    fun currentSurfaceProvider(): Preview.SurfaceProvider? = surfaceProvider

    fun setSurfaceProvider(provider: Preview.SurfaceProvider?) {
        if (surfaceProvider === provider) return
        surfaceProvider = provider
        if (provider != null) _previewError.value = null
        for (listener in listeners) {
            listener(provider)
        }
    }

    fun clearSurfaceProvider(provider: Preview.SurfaceProvider) {
        if (surfaceProvider === provider) setSurfaceProvider(null)
    }

    fun addListener(listener: (Preview.SurfaceProvider?) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (Preview.SurfaceProvider?) -> Unit) {
        listeners.remove(listener)
    }

    fun reportError(message: String?) {
        _previewError.value = message
    }
}
