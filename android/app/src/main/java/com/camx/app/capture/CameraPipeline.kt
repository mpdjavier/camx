package com.camx.app.capture

import android.content.ContentValues
import android.content.Context
import android.provider.DocumentsContract
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import org.webrtc.VideoFrame
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

sealed interface RecordingEvent {
    data class Started(val path: String) : RecordingEvent
    data class Progress(val durationMs: Long) : RecordingEvent
    data object Paused : RecordingEvent
    data object Resumed : RecordingEvent
    data class Finalized(val path: String, val durationMs: Long, val error: String?) : RecordingEvent
    data class Failed(val message: String) : RecordingEvent
}

sealed interface PhotoEvent {
    data class Saved(val path: String) : PhotoEvent
    data class Failed(val message: String) : PhotoEvent
}

/**
 * Pipeline único de cámara:
 *  - ImageAnalysis alimenta WebRTC cuando hay un visor conectado.
 *  - VideoCapture/Recorder graba MP4 localmente, con pausa y reanudación.
 *  - ImageCapture toma fotos JPG silenciosas en máxima calidad (si el equipo
 *    soporta video + análisis + foto a la vez; si no, las fotos quedan avisadas).
 *  - Preview se vincula solo mientras el visor local de la app está activado y
 *    en primer plano (desactivado por defecto); si hay una grabación en curso,
 *    los cambios del visor se aplican al terminar para no interrumpirla.
 *
 * La cámara queda activa mientras el servicio viva, aunque no haya PC ni grabación.
 */
class CameraPipeline(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onCameraReady: () -> Unit,
    private val onCameraError: (String) -> Unit,
    private val onRecordingEvent: (RecordingEvent) -> Unit,
    private val onPhotoEvent: (PhotoEvent) -> Unit = {},
    private val onZoomChanged: (ratio: Float, min: Float, max: Float) -> Unit = { _, _, _ -> },
    private val localPreviewBridge: LocalPreviewBridge = LocalPreviewBridge(),
) {
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "CamX-FrameBridge").apply { isDaemon = true }
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var imageCapture: ImageCapture? = null
    private var previewSurfaceProvider: Preview.SurfaceProvider? = null
    private var appliedPreviewProvider: Preview.SurfaceProvider? = null
    private var observedCamera: Camera? = null
    private var rebindingPreview = false
    private var recording: Recording? = null
    private var currentTarget: RecordingTarget? = null

    private val previewListener: (Preview.SurfaceProvider?) -> Unit = { provider ->
        handlePreviewProviderChanged(provider)
    }

    private val zoomObserver = Observer<ZoomState> { zoom ->
        if (started) {
            onZoomChanged(zoom.zoomRatio, zoom.minZoomRatio, zoom.maxZoomRatio)
        }
    }

    private val cameraStateObserver = Observer<CameraState> { state ->
        if (started &&
            !rebindingPreview &&
            state.type == CameraState.Type.CLOSED &&
            state.error != null
        ) {
            val reason = state.error?.code?.let { cameraErrorText(it) } ?: "error desconocido"
            fail("La cámara se cerró: $reason")
        }
    }

    @Volatile
    private var photoInFlight = false

    @Volatile
    private var started = false

    /** Consumidores de frames WebRTC por clave ("pc", "wear", etc.). */
    private val frameConsumers = ConcurrentHashMap<String, (VideoFrame) -> Unit>()

    @Volatile
    private var lastFrameTimestampNs = 0L

    @Volatile
    private var readyReported = false

    fun start() {
        if (started) return
        started = true
        localPreviewBridge.addListener(previewListener)
        previewSurfaceProvider = localPreviewBridge.currentSurfaceProvider()
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!started) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                val selector = CameraSelector.DEFAULT_BACK_CAMERA
                if (!provider.hasCamera(selector)) {
                    fail("Este dispositivo no tiene cámara trasera disponible.")
                    return@addListener
                }

                // FHD si la cámara lo soporta; si no, la mejor calidad inferior (HD, SD, etc.).
                val qualitySelector = QualitySelector.from(
                    Quality.FHD,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD),
                )
                val recorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .build()
                val capture = VideoCapture.withOutput(recorder)

                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(960, 540))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageRotationEnabled(true)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                analysis.setAnalyzer(analysisExecutor, ::analyzeFrame)

                val photo = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                    .setJpegQuality(100)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                            .build(),
                    )
                    .build()

                val previewProvider = previewSurfaceProvider
                val previewUseCase = previewProvider?.let { surfaceProvider ->
                    Preview.Builder().build().also { it.setSurfaceProvider(surfaceProvider) }
                }

                videoCapture = capture
                imageAnalysis = analysis

                var previewActivated = false
                var photoBound = true
                var bound: Camera? = null

                if (previewUseCase != null) {
                    bound = tryBindUseCases(selector, capture, analysis, photo, previewUseCase)
                    if (bound != null) previewActivated = true
                }
                if (bound == null) {
                    // Sin visor, con foto (comportamiento previo).
                    bound = tryBindUseCases(selector, capture, analysis, photo, null)
                }
                if (bound == null) {
                    // Algunos equipos no permiten video + análisis + foto simultáneos.
                    Log.w(TAG, "La cámara no soporta foto junto a video; fotos deshabilitadas")
                    photoBound = false
                    bound = tryBindUseCases(selector, capture, analysis, null, previewUseCase)
                    if (bound != null) {
                        previewActivated = previewUseCase != null
                    } else {
                        bound = tryBindUseCases(selector, capture, analysis, null, null)
                    }
                }
                val camera = bound
                    ?: throw IllegalStateException("La cámara no soporta la combinación de captura requerida.")
                if (previewUseCase != null && !previewActivated) {
                    localPreviewBridge.reportError(
                        "Esta cámara no admite el visor junto con la captura; el visor queda desactivado.",
                    )
                }
                appliedPreviewProvider = if (previewActivated) previewProvider else null
                boundCamera = camera
                imageCapture = if (photoBound) photo else null
                observeCameraOnce(camera)

                if (started) {
                    readyReported = true
                    onCameraReady()
                }
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo iniciar CameraX", e)
                fail("No se pudo iniciar la cámara: ${e.message ?: e.javaClass.simpleName}")
            }
        }, mainExecutor)
    }

    /**
     * Registra o libera un consumidor de frames (uno por visor: PC, reloj…).
     * Varios visores pueden recibir el mismo frame simultáneamente.
     */
    fun setFrameConsumer(key: String, consumer: ((VideoFrame) -> Unit)?) {
        if (consumer == null) {
            frameConsumers.remove(key)
        } else {
            val wasEmpty = frameConsumers.isEmpty()
            frameConsumers[key] = consumer
            if (wasEmpty) lastFrameTimestampNs = 0L
        }
    }

    /** Debe llamarse en el hilo principal. Ajusta el zoom dentro del rango soportado por la cámara. */
    fun setZoomRatio(ratio: Float): String? {
        if (!started) return "La cámara no está activa."
        val camera = boundCamera ?: return "La cámara todavía se está iniciando."
        val zoomState = camera.cameraInfo.zoomState.value
        val min = zoomState?.minZoomRatio ?: 1f
        val max = zoomState?.maxZoomRatio ?: 1f
        if (max - min <= 0.02f) return "Esta cámara no soporta ajuste de zoom."
        val clamped = ratio.coerceIn(min, max)
        return try {
            camera.cameraControl.setZoomRatio(clamped)
            null
        } catch (e: Exception) {
            "No se pudo ajustar el zoom: ${e.message ?: "error"}"
        }
    }

    /** Debe llamarse en el hilo principal. */
    fun startRecording(treeUriString: String? = null) {
        if (!started) {
            onRecordingEvent(RecordingEvent.Failed("La cámara no está activa."))
            return
        }
        if (recording != null) {
            onRecordingEvent(RecordingEvent.Failed("Ya hay una grabación en curso."))
            return
        }
        val capture = videoCapture
        if (capture == null) {
            onRecordingEvent(RecordingEvent.Failed("La cámara todavía se está iniciando."))
            return
        }

        var target: RecordingTarget? = null
        try {
            val created = RecordingStorage.createRecordingTarget(context, treeUriString)
            target = created
            currentTarget = created
            val pending = when {
                created.localFile != null -> {
                    val options = FileOutputOptions.Builder(created.localFile).build()
                    capture.output.prepareRecording(context, options)
                }

                created.pfd != null -> {
                    val options = FileDescriptorOutputOptions.Builder(created.pfd).build()
                    capture.output.prepareRecording(context, options)
                }

                else -> throw IllegalStateException("Destino de grabación inválido.")
            }
            recording = pending.start(mainExecutor) { event -> handleRecordEvent(event, created) }
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo iniciar la grabación", e)
            runCatching { target?.pfd?.close() }
            target?.documentUri?.let { uri ->
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            }
            currentTarget = null
            recording = null
            onRecordingEvent(
                RecordingEvent.Failed("No se pudo iniciar la grabación: ${e.message ?: e.javaClass.simpleName}"),
            )
        }
    }

    /**
     * Toma una foto JPG silenciosa en máxima calidad y la guarda en la carpeta
     * configurada. Devuelve null si CameraX aceptó la captura; el resultado real
     * llega por onPhotoEvent. Debe llamarse en el hilo principal.
     */
    fun capturePhoto(treeUriString: String? = null): String? {
        if (!started) return "La cámara no está activa."
        if (photoInFlight) return "Ya se está tomando una foto."
        val capture = imageCapture
            ?: return "Esta cámara no permite fotos mientras el video está activo."
        val target = try {
            RecordingStorage.createPhotoTarget(context, treeUriString)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo preparar la foto", e)
            return e.message ?: "No se pudo preparar el archivo de la foto."
        }

        val options = try {
            when {
                target.localFile != null -> {
                    ImageCapture.OutputFileOptions.Builder(target.localFile).build()
                }

                target.documentUri != null -> {
                    ImageCapture.OutputFileOptions.Builder(
                        context.contentResolver,
                        target.documentUri,
                        ContentValues(),
                    ).build()
                }

                else -> throw IllegalStateException("Destino de foto inválido.")
            }
        } catch (e: Exception) {
            cleanupPhotoTarget(target)
            return e.message ?: "No se pudo preparar el archivo de la foto."
        }

        photoInFlight = true
        return try {
            capture.takePicture(
                options,
                mainExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        photoInFlight = false
                        if (started) syncPreviewWithProvider()
                        onPhotoEvent(PhotoEvent.Saved(target.displayPath))
                    }

                    override fun onError(exception: ImageCaptureException) {
                        photoInFlight = false
                        cleanupPhotoTarget(target)
                        Log.e(TAG, "Falló la captura de foto", exception)
                        if (started) syncPreviewWithProvider()
                        onPhotoEvent(PhotoEvent.Failed(photoErrorText(exception)))
                    }
                },
            )
            null
        } catch (e: Exception) {
            photoInFlight = false
            cleanupPhotoTarget(target)
            "No se pudo tomar la foto: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun cleanupPhotoTarget(target: RecordingTarget) {
        runCatching { target.localFile?.delete() }
        target.documentUri?.let { uri ->
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
        }
    }

    private fun photoErrorText(exception: ImageCaptureException): String {
        val base = when (exception.imageCaptureError) {
            ImageCapture.ERROR_FILE_IO -> "no se pudo escribir el archivo"
            ImageCapture.ERROR_CAMERA_CLOSED -> "la cámara se cerró durante la captura"
            ImageCapture.ERROR_CAPTURE_FAILED -> "la cámara no pudo capturar la imagen"
            ImageCapture.ERROR_INVALID_CAMERA -> "la cámara no es válida para fotos"
            else -> "error de captura"
        }
        val detail = exception.message?.takeIf { it.isNotBlank() }
        return "No se pudo tomar la foto: $base" + if (detail != null) " ($detail)" else ""
    }

    /** Devuelve null si la operación se aceptó, o un mensaje de error. */
    fun pauseRecording(): String? {
        val rec = recording ?: return "No hay una grabación en curso."
        return try {
            rec.pause()
            null
        } catch (e: IllegalStateException) {
            "No se pudo pausar: ${e.message ?: "estado inválido"}"
        }
    }

    fun resumeRecording(): String? {
        val rec = recording ?: return "No hay una grabación en curso."
        return try {
            rec.resume()
            null
        } catch (e: IllegalStateException) {
            "No se pudo reanudar: ${e.message ?: "estado inválido"}"
        }
    }

    fun stopRecording(): String? {
        val rec = recording ?: return "No hay una grabación en curso."
        return try {
            rec.stop()
            null
        } catch (e: IllegalStateException) {
            "No se pudo detener la grabación: ${e.message ?: "estado inválido"}"
        }
    }

    fun stop() {
        if (!started && cameraProvider == null) return
        started = false
        localPreviewBridge.removeListener(previewListener)
        frameConsumers.clear()
        try {
            recording?.stop()
        } catch (_: Exception) {
            // La grabación ya pudo haberse finalizado.
        }
        recording = null
        runCatching { currentTarget?.pfd?.close() }
        currentTarget = null
        removeCameraObservers()
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Log.w(TAG, "Error al desbindear CameraX", e)
        }
        try {
            imageAnalysis?.clearAnalyzer()
        } catch (_: Exception) {
            // Sin analyzer activo.
        }
        imageAnalysis = null
        videoCapture = null
        imageCapture = null
        previewSurfaceProvider = null
        appliedPreviewProvider = null
        rebindingPreview = false
        photoInFlight = false
        boundCamera = null
        cameraProvider = null
        localPreviewBridge.reportError(null)
        analysisExecutor.shutdown()
    }

    private fun tryBindUseCases(
        selector: CameraSelector,
        capture: VideoCapture<Recorder>,
        analysis: ImageAnalysis,
        photo: ImageCapture?,
        preview: Preview?,
    ): Camera? {
        val provider = cameraProvider ?: return null
        return try {
            provider.unbindAll()
            val useCases = buildList {
                add(capture)
                add(analysis)
                if (photo != null) add(photo)
                if (preview != null) add(preview)
            }
            provider.bindToLifecycle(lifecycleOwner, selector, *useCases.toTypedArray())
        } catch (e: IllegalArgumentException) {
            Log.w(
                TAG,
                "Combinación de casos de uso no soportada (foto=${photo != null}, visor=${preview != null})",
                e,
            )
            preview?.let { useCase -> runCatching { provider.unbind(useCase) } }
            null
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo vincular CameraX", e)
            null
        }
    }

    private fun observeCameraOnce(camera: Camera) {
        if (observedCamera === camera) return
        removeCameraObservers()
        observedCamera = camera
        camera.cameraInfo.zoomState.observe(lifecycleOwner, zoomObserver)
        camera.cameraInfo.cameraState.observe(lifecycleOwner, cameraStateObserver)
    }

    private fun removeCameraObservers() {
        observedCamera?.let { old ->
            runCatching { old.cameraInfo.zoomState.removeObserver(zoomObserver) }
            runCatching { old.cameraInfo.cameraState.removeObserver(cameraStateObserver) }
        }
        observedCamera = null
    }

    private fun handlePreviewProviderChanged(provider: Preview.SurfaceProvider?) {
        previewSurfaceProvider = provider
        if (!started || cameraProvider == null) return
        syncPreviewWithProvider()
    }

    /**
     * Aplica el estado deseado del visor local. Si hay una grabación en curso,
     * el cambio se difiere hasta que finalice para no interrumpirla.
     */
    private fun syncPreviewWithProvider() {
        val desired = previewSurfaceProvider
        if (desired === appliedPreviewProvider) return
        if (recording != null || photoInFlight) {
            if (desired != null && recording != null) {
                localPreviewBridge.reportError("El visor se activará cuando se detenga la grabación.")
            }
            return
        }
        if (desired == null) {
            detachPreview()
        } else {
            attachPreview(desired)
        }
    }

    private fun attachPreview(provider: Preview.SurfaceProvider) {
        val capture = videoCapture ?: return
        val analysis = imageAnalysis ?: return
        if (cameraProvider == null) return
        val selector = CameraSelector.DEFAULT_BACK_CAMERA
        val newPreview = Preview.Builder().build().also { it.setSurfaceProvider(provider) }
        val photo = imageCapture

        rebindingPreview = true
        try {
            val withPreview = tryBindUseCases(selector, capture, analysis, photo, newPreview)
            if (withPreview != null) {
                appliedPreviewProvider = provider
                boundCamera = withPreview
                localPreviewBridge.reportError(null)
                observeCameraOnce(withPreview)
                return
            }

            // La cámara no admite el visor con la configuración actual: restaurar sin visor.
            appliedPreviewProvider = null
            var usedPhoto = photo
            var restored = tryBindUseCases(selector, capture, analysis, photo, null)
            if (restored == null && photo != null) {
                usedPhoto = null
                restored = tryBindUseCases(selector, capture, analysis, null, null)
            }
            if (restored == null) {
                fail("No se pudo reanudar la cámara tras fallar el visor.")
                return
            }
            imageCapture = usedPhoto
            boundCamera = restored
            localPreviewBridge.reportError(
                if (usedPhoto != null) {
                    "Esta cámara no admite el visor junto con la captura; el visor queda desactivado."
                } else {
                    "Esta cámara no admite el visor; queda desactivado."
                },
            )
            observeCameraOnce(restored)
        } finally {
            rebindingPreview = false
        }
    }

    private fun detachPreview() {
        val capture = videoCapture
        val analysis = imageAnalysis
        if (cameraProvider == null || capture == null || analysis == null) {
            appliedPreviewProvider = null
            return
        }
        val selector = CameraSelector.DEFAULT_BACK_CAMERA
        rebindingPreview = true
        try {
            val camera = tryBindUseCases(selector, capture, analysis, imageCapture, null)
            if (camera == null) {
                appliedPreviewProvider = null
                fail("No se pudo reanudar la cámara sin el visor.")
                return
            }
            boundCamera = camera
            appliedPreviewProvider = null
            localPreviewBridge.reportError(null)
            observeCameraOnce(camera)
        } finally {
            rebindingPreview = false
        }
    }

    private fun analyzeFrame(image: ImageProxy) {
        try {
            if (!started) return
            val consumers = frameConsumers.values.toList()
            if (consumers.isEmpty()) return
            val timestampNs = image.imageInfo.timestamp.takeIf { it > 0L } ?: System.nanoTime()
            val last = lastFrameTimestampNs
            if (last != 0L && timestampNs >= last && timestampNs - last < MIN_FRAME_INTERVAL_NS) {
                return
            }
            lastFrameTimestampNs = timestampNs

            val frame = YuvConverter.toVideoFrame(image)
            try {
                for (consumer in consumers) {
                    try {
                        consumer(frame)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Frame descartado por un consumidor", t)
                    }
                }
            } finally {
                frame.release()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Frame descartado", t)
        } finally {
            image.close()
        }
    }

    private fun handleRecordEvent(event: VideoRecordEvent, target: RecordingTarget) {
        when (event) {
            is VideoRecordEvent.Start -> {
                onRecordingEvent(RecordingEvent.Started(target.displayPath))
            }

            is VideoRecordEvent.Status -> {
                onRecordingEvent(
                    RecordingEvent.Progress(event.recordingStats.recordedDurationNanos / 1_000_000L),
                )
            }

            is VideoRecordEvent.Pause -> onRecordingEvent(RecordingEvent.Paused)

            is VideoRecordEvent.Resume -> onRecordingEvent(RecordingEvent.Resumed)

            is VideoRecordEvent.Finalize -> {
                recording = null
                if (currentTarget === target) currentTarget = null
                runCatching { target.pfd?.close() }
                if (started) syncPreviewWithProvider()

                val durationMs = event.recordingStats.recordedDurationNanos / 1_000_000L
                val outputPath = if (target.localFile != null) {
                    val uriPath = event.outputResults.outputUri.path
                    if (!uriPath.isNullOrBlank()) File(uriPath).absolutePath else target.displayPath
                } else {
                    target.displayPath
                }

                if (event.error == VideoRecordEvent.Finalize.ERROR_NONE) {
                    onRecordingEvent(RecordingEvent.Finalized(outputPath, durationMs, null))
                } else {
                    if (durationMs == 0L && target.documentUri != null) {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, target.documentUri) }
                    }
                    val cause = event.cause?.message?.takeIf { it.isNotBlank() }
                    val message = finalizeErrorText(event.error) + if (cause != null) " ($cause)" else ""
                    onRecordingEvent(RecordingEvent.Finalized(outputPath, durationMs, message))
                }
            }
        }
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        val wasReady = readyReported
        readyReported = false
        if (started || wasReady) {
            onCameraError(message)
        }
    }

    private fun cameraErrorText(code: Int): String = when (code) {
        CameraState.ERROR_CAMERA_IN_USE -> "la cámara está siendo usada por otra app"
        CameraState.ERROR_MAX_CAMERAS_IN_USE -> "se alcanzó el máximo de cámaras en uso"
        CameraState.ERROR_CAMERA_DISABLED -> "la cámara está deshabilitada por el sistema"
        CameraState.ERROR_CAMERA_FATAL_ERROR -> "error fatal de cámara"
        CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "modo No molestar activo"
        else -> "código $code"
    }

    private fun finalizeErrorText(code: Int): String = when (code) {
        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "Almacenamiento insuficiente"
        VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED -> "Falló el codificador de video"
        VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR -> "Error del grabador"
        VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> "No se generaron datos de video válidos"
        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "La cámara se desactivó durante la grabación"
        VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> "Se alcanzó el límite de tamaño"
        VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> "Se alcanzó el límite de duración"
        VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS -> "Opciones de salida inválidas"
        VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED -> "La grabación fue recolectada por el sistema"
        else -> "Error de grabación (código $code)"
    }

    private companion object {
        const val TAG = "CamXPipeline"
        const val MIN_FRAME_INTERVAL_NS = 66_000_000L // ~15 fps para el puente WebRTC
    }
}
