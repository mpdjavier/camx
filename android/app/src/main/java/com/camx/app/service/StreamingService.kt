package com.camx.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.camx.app.CamXApp
import com.camx.app.CamXState
import com.camx.app.MainActivity
import com.camx.app.R
import com.camx.app.RecordingPhase
import com.camx.app.SessionPhase
import com.camx.app.SignalingPhase
import com.camx.app.ZoomLevels
import com.camx.app.capture.CameraPipeline
import com.camx.app.capture.PhotoEvent
import com.camx.app.capture.RecordingEvent
import com.camx.app.stream.ControlCommand
import com.camx.app.stream.PcStreamingManager
import com.camx.app.stream.WearLinkManager
import com.camx.app.widget.CamXWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

/**
 * Servicio en primer plano de tipo camera.
 *
 * Responsabilidades:
 *  - Mantener la cámara activa en segundo plano / pantalla apagada.
 *  - Poseer el pipeline de captura y grabación local.
 *  - Mantener la conexión opcional con la PC.
 *  - Exponer acciones de grabación para la UI, la notificación y la PC.
 *
 * La grabación NO arranca automáticamente al iniciar la transmisión.
 */
class StreamingService : Service() {

    companion object {
        private const val TAG = "CamXService"
        private const val CHANNEL_ID = "camx_streaming"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.camx.app.action.START"
        const val ACTION_STOP = "com.camx.app.action.STOP"
        const val ACTION_RECORD_START = "com.camx.app.action.RECORD_START"
        const val ACTION_RECORD_PAUSE = "com.camx.app.action.RECORD_PAUSE"
        const val ACTION_RECORD_RESUME = "com.camx.app.action.RECORD_RESUME"
        const val ACTION_RECORD_STOP = "com.camx.app.action.RECORD_STOP"
        const val ACTION_QUICK_RECORD_START = "com.camx.app.action.QUICK_RECORD_START"
        const val ACTION_TAKE_PHOTO = "com.camx.app.action.TAKE_PHOTO"
        const val ACTION_SET_ZOOM = "com.camx.app.action.SET_ZOOM"
        const val ACTION_ZOOM_OUT = "com.camx.app.action.ZOOM_OUT"
        const val ACTION_ZOOM_IN = "com.camx.app.action.ZOOM_IN"
        const val EXTRA_ZOOM_RATIO = "zoom_ratio"

        fun start(context: Context) {
            val intent = Intent(context, StreamingService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, StreamingService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun command(context: Context, action: String) {
            val intent = Intent(context, StreamingService::class.java).setAction(action)
            context.startService(intent)
        }

        fun setZoom(context: Context, ratio: Float) {
            val intent = Intent(context, StreamingService::class.java)
                .setAction(ACTION_SET_ZOOM)
                .putExtra(EXTRA_ZOOM_RATIO, ratio)
            context.startService(intent)
        }

        fun takePhoto(context: Context) {
            val intent = Intent(context, StreamingService::class.java).setAction(ACTION_TAKE_PHOTO)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private lateinit var app: CamXApp

    private var sessionStarted = false
    private var foregroundStarted = false
    private var pendingAutoRecord = false
    private var pendingAutoPhoto = false
    private var sessionScope: CoroutineScope? = null
    private var settingsJob: Job? = null
    private var lifecycleOwner: ServiceLifecycleOwner? = null
    private var pipeline: CameraPipeline? = null
    private var pcManager: PcStreamingManager? = null
    private var wearManager: WearLinkManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        app = application as CamXApp
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!sessionStarted) startSession(autoRecord = false) else updateNotification()
            }

            ACTION_STOP -> stopSession()

            ACTION_QUICK_RECORD_START -> {
                if (!sessionStarted) {
                    startSession(autoRecord = true)
                } else {
                    val state = app.streamStateStore.state.value
                    if (state.session == SessionPhase.STARTING) {
                        pendingAutoRecord = true
                    } else if (state.canStartRecording) {
                        executeRecordCommand(ControlCommand.RECORD_START)
                    }
                }
            }

            ACTION_TAKE_PHOTO -> requestPhotoCapture()

            ACTION_SET_ZOOM -> {
                val ratio = intent.getFloatExtra(EXTRA_ZOOM_RATIO, Float.NaN)
                if (!ratio.isNaN() && ratio.isFinite()) {
                    setZoomRatio(ratio)?.let { Log.w(TAG, "No se pudo ajustar zoom: $it") }
                }
            }

            ACTION_ZOOM_OUT -> stepZoom(increase = false)

            ACTION_ZOOM_IN -> stepZoom(increase = true)

            ACTION_RECORD_START -> executeRecordCommand(ControlCommand.RECORD_START)?.let {
                Log.w(TAG, "No se pudo iniciar grabación: $it")
            }

            ACTION_RECORD_PAUSE -> executeRecordCommand(ControlCommand.RECORD_PAUSE)?.let {
                Log.w(TAG, "No se pudo pausar grabación: $it")
            }

            ACTION_RECORD_RESUME -> executeRecordCommand(ControlCommand.RECORD_RESUME)?.let {
                Log.w(TAG, "No se pudo reanudar grabación: $it")
            }

            ACTION_RECORD_STOP -> executeRecordCommand(ControlCommand.RECORD_STOP)?.let {
                Log.w(TAG, "No se pudo detener grabación: $it")
            }

            else -> {
                if (!sessionStarted) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (sessionStarted || pipeline != null || pcManager != null || wearManager != null) {
            val wasActive = sessionStarted
            cleanupSession()
            if (wasActive) {
                app.streamStateStore.resetForIdle()
            }
        } else {
            releaseLocks()
        }
        stopForegroundCompat()
        CamXWidgetProvider.requestUpdate(this)
        super.onDestroy()
    }

    private fun startSession(autoRecord: Boolean, autoPhoto: Boolean = false) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingAutoRecord = false
            pendingAutoPhoto = false
            app.streamStateStore.update { current ->
                CamXState(
                    session = SessionPhase.ERROR,
                    sessionError = "Abrí CamX y concedé el permiso de cámara primero.",
                    lastRecordingFile = current.lastRecordingFile,
                    lastPhotoFile = current.lastPhotoFile,
                )
            }
            CamXWidgetProvider.requestUpdate(this)
            stopSelf()
            return
        }

        pendingAutoRecord = autoRecord
        pendingAutoPhoto = autoPhoto
        val initialSettings = app.settingsStore.settings.value
        app.streamStateStore.update { current ->
            CamXState(
                session = SessionPhase.STARTING,
                cameraActive = false,
                sessionError = null,
                recording = RecordingPhase.IDLE,
                recordingDurationMs = 0L,
                recordingFile = null,
                lastRecordingFile = current.lastRecordingFile,
                recordingError = null,
                photoInProgress = false,
                lastPhotoFile = current.lastPhotoFile,
                photoError = null,
                signaling = SignalingPhase.DISABLED,
                signalingMessage = "Iniciando cámara…",
                dataChannelOpen = false,
                appliedHost = "",
                appliedPort = initialSettings.port,
            )
        }

        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            foregroundStarted = true
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo entrar en primer plano", t)
            app.streamStateStore.update { current ->
                CamXState(
                    session = SessionPhase.ERROR,
                    sessionError = "No se pudo iniciar el servicio en primer plano: ${t.message ?: "permiso denegado"}",
                    lastRecordingFile = current.lastRecordingFile,
                )
            }
            stopSelf()
            return
        }

        sessionStarted = true
        acquireLocks()

        val owner = ServiceLifecycleOwner().also {
            lifecycleOwner = it
            it.start()
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        sessionScope = scope

        val cameraPipeline = CameraPipeline(
            context = applicationContext,
            lifecycleOwner = owner,
            onCameraReady = { if (sessionStarted) handleCameraReady() },
            onCameraError = { message -> if (sessionStarted) handleCameraFailure(message) },
            onRecordingEvent = { event -> handleRecordingEvent(event) },
            onPhotoEvent = { event -> handlePhotoEvent(event) },
            onZoomChanged = { ratio, min, max -> if (sessionStarted) handleZoomChanged(ratio, min, max) },
            localPreviewBridge = app.localPreviewBridge,
        )
        pipeline = cameraPipeline

        val manager = PcStreamingManager(
            context = applicationContext,
            stateStore = app.streamStateStore,
            onFrameConsumerChanged = { consumer -> cameraPipeline.setFrameConsumer("pc", consumer) },
            onCommand = { command -> executeRecordCommand(command) },
            onTakePhoto = { takePhoto() },
            onSetZoom = { ratio -> setZoomRatio(ratio) },
        )
        pcManager = manager
        manager.start(initialSettings)

        // Enlace directo con el reloj Wear OS (independiente de la PC).
        val wear = WearLinkManager(
            context = applicationContext,
            stateStore = app.streamStateStore,
            onFrameConsumerChanged = { consumer -> cameraPipeline.setFrameConsumer("wear", consumer) },
            onCommand = { command -> executeRecordCommand(command) },
            onTakePhoto = { takePhoto() },
            onSetZoom = { ratio -> setZoomRatio(ratio) },
        )
        wearManager = wear
        wear.start()

        settingsJob = scope.launch {
            app.settingsStore.settings.collect { settings ->
                if (sessionStarted) {
                    manager.updateSettings(settings)
                    updateNotification()
                }
            }
        }

        CamXWidgetProvider.requestUpdate(this)
        cameraPipeline.start()
    }

    private fun requestPhotoCapture() {
        if (!sessionStarted) {
            startSession(autoRecord = false, autoPhoto = true)
            return
        }
        val state = app.streamStateStore.state.value
        when (state.session) {
            SessionPhase.STARTING -> pendingAutoPhoto = true
            SessionPhase.ACTIVE -> takePhoto()?.let { Log.w(TAG, "No se pudo tomar la foto: $it") }
            else -> startSession(autoRecord = false, autoPhoto = true)
        }
    }

    private fun takePhoto(): String? {
        if (!sessionStarted) return "La cámara no está activa."
        val state = app.streamStateStore.state.value
        if (state.session != SessionPhase.ACTIVE) return "La cámara todavía se está iniciando."
        if (state.photoInProgress) return "Ya se está tomando una foto."
        val cam = pipeline ?: return "La cámara no está disponible."

        updateState(notify = true) {
            it.copy(
                photoInProgress = true,
                photoError = null,
            )
        }
        val error = cam.capturePhoto(app.settingsStore.recordingTreeUri.value)
        if (error != null) {
            updateState(notify = true) {
                it.copy(
                    photoInProgress = false,
                    photoError = error,
                )
            }
            return error
        }
        return null
    }

    private fun handlePhotoEvent(event: PhotoEvent) {
        when (event) {
            is PhotoEvent.Saved -> {
                if (!sessionStarted) {
                    app.streamStateStore.update {
                        it.copy(
                            photoInProgress = false,
                            lastPhotoFile = event.path,
                            photoError = null,
                        )
                    }
                    return
                }
                updateState(notify = true) {
                    it.copy(
                        photoInProgress = false,
                        lastPhotoFile = event.path,
                        photoError = null,
                    )
                }
            }

            is PhotoEvent.Failed -> {
                val message = event.message
                if (!sessionStarted) {
                    app.streamStateStore.update { it.copy(photoInProgress = false) }
                    return
                }
                updateState(notify = true) {
                    it.copy(
                        photoInProgress = false,
                        photoError = message,
                    )
                }
            }
        }
    }

    private fun handleCameraReady() {
        updateState(notify = true) {
            it.copy(
                session = SessionPhase.ACTIVE,
                cameraActive = true,
                sessionError = null,
            )
        }
        if (pendingAutoRecord) {
            pendingAutoRecord = false
            executeRecordCommand(ControlCommand.RECORD_START)?.let {
                Log.w(TAG, "No se pudo iniciar la grabación rápida: $it")
            }
        } else if (pendingAutoPhoto) {
            pendingAutoPhoto = false
            takePhoto()?.let {
                Log.w(TAG, "No se pudo tomar la foto rápida: $it")
            }
        }
    }

    private fun handleZoomChanged(ratio: Float, min: Float, max: Float) {
        val prev = app.streamStateStore.state.value
        val changed = abs(prev.zoomRatio - ratio) >= 0.01f ||
            abs(prev.minZoomRatio - min) >= 0.01f ||
            abs(prev.maxZoomRatio - max) >= 0.01f
        if (!changed) return
        app.streamStateStore.update {
            it.copy(
                zoomRatio = ratio,
                minZoomRatio = min,
                maxZoomRatio = max,
            )
        }
        pushStreamState()
        CamXWidgetProvider.requestUpdate(this)
    }

    private fun setZoomRatio(ratio: Float): String? {
        if (!sessionStarted) return "La cámara no está activa."
        val cam = pipeline ?: return "La cámara no está disponible."
        return cam.setZoomRatio(ratio)
    }

    private fun stepZoom(increase: Boolean) {
        if (!sessionStarted) return
        val state = app.streamStateStore.state.value
        if (state.session != SessionPhase.ACTIVE || !state.hasZoom) return
        val next = ZoomLevels.step(
            current = state.zoomRatio,
            minZoom = state.minZoomRatio,
            maxZoom = state.maxZoomRatio,
            increase = increase,
        ) ?: return
        setZoomRatio(next)?.let {
            Log.w(TAG, "No se pudo ajustar zoom: $it")
            return
        }
        // Actualización optimista: si el usuario toca varias veces seguidas, cada paso
        // parte del preset anterior sin esperar a que CameraX emita el nuevo zoomState.
        app.streamStateStore.update { it.copy(zoomRatio = next) }
        CamXWidgetProvider.requestUpdate(this)
        pushStreamState()
    }

    private fun handleCameraFailure(message: String) {
        if (!sessionStarted) return
        cleanupSession()
        app.streamStateStore.update { current ->
            CamXState(
                session = SessionPhase.ERROR,
                sessionError = message,
                lastRecordingFile = current.lastRecordingFile,
                lastPhotoFile = current.lastPhotoFile,
            )
        }
        CamXWidgetProvider.requestUpdate(this)
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopSession() {
        if (!sessionStarted && pipeline == null && pcManager == null && wearManager == null) {
            CamXWidgetProvider.requestUpdate(this)
            stopForegroundCompat()
            stopSelf()
            return
        }
        cleanupSession()
        app.streamStateStore.resetForIdle()
        CamXWidgetProvider.requestUpdate(this)
        stopForegroundCompat()
        stopSelf()
    }

    private fun cleanupSession() {
        sessionStarted = false
        pendingAutoRecord = false
        pendingAutoPhoto = false

        settingsJob?.cancel()
        settingsJob = null
        sessionScope?.cancel()
        sessionScope = null

        pipeline?.setFrameConsumer("pc", null)
        pipeline?.setFrameConsumer("wear", null)
        pcManager?.stop()
        pcManager = null
        wearManager?.stop()
        wearManager = null

        pipeline?.stop()
        pipeline = null

        lifecycleOwner?.stop()
        lifecycleOwner = null

        releaseLocks()
    }

    private fun stopForegroundCompat() {
        if (foregroundStarted) {
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo quitar la notificación en primer plano", t)
            }
            foregroundStarted = false
        }
    }

    private fun executeRecordCommand(command: ControlCommand): String? = when (command) {
        ControlCommand.RECORD_START -> startRecording()
        ControlCommand.RECORD_PAUSE -> pauseRecording()
        ControlCommand.RECORD_RESUME -> resumeRecording()
        ControlCommand.RECORD_STOP -> stopRecording()
    }

    private fun startRecording(): String? {
        if (!sessionStarted) return "La cámara no está activa."
        val state = app.streamStateStore.state.value
        if (state.session != SessionPhase.ACTIVE) return "La cámara todavía se está iniciando."
        if (state.recording != RecordingPhase.IDLE && state.recording != RecordingPhase.ERROR) {
            return "Ya hay una grabación en curso."
        }
        val cam = pipeline ?: return "La cámara no está disponible."

        updateState(notify = true) {
            it.copy(
                recording = RecordingPhase.STARTING,
                recordingDurationMs = 0L,
                recordingFile = null,
                recordingError = null,
            )
        }
        cam.startRecording(app.settingsStore.recordingTreeUri.value)
        return null
    }

    private fun pauseRecording(): String? {
        if (!sessionStarted) return "La cámara no está activa."
        val state = app.streamStateStore.state.value
        if (state.recording != RecordingPhase.RECORDING) {
            return "No hay una grabación activa para pausar."
        }
        val cam = pipeline ?: return "La cámara no está disponible."
        val error = cam.pauseRecording()
        if (error != null) {
            updateState(notify = true) { it.copy(recordingError = error) }
            return error
        }
        updateState(notify = true) {
            it.copy(recording = RecordingPhase.PAUSED, recordingError = null)
        }
        return null
    }

    private fun resumeRecording(): String? {
        if (!sessionStarted) return "La cámara no está activa."
        val state = app.streamStateStore.state.value
        if (state.recording != RecordingPhase.PAUSED) {
            return "No hay una grabación pausada para reanudar."
        }
        val cam = pipeline ?: return "La cámara no está disponible."
        val error = cam.resumeRecording()
        if (error != null) {
            updateState(notify = true) { it.copy(recordingError = error) }
            return error
        }
        updateState(notify = true) {
            it.copy(recording = RecordingPhase.RECORDING, recordingError = null)
        }
        return null
    }

    private fun stopRecording(): String? {
        if (!sessionStarted) return "La cámara no está activa."
        val state = app.streamStateStore.state.value
        if (state.recording != RecordingPhase.STARTING &&
            state.recording != RecordingPhase.RECORDING &&
            state.recording != RecordingPhase.PAUSED
        ) {
            return "No hay una grabación en curso."
        }
        val cam = pipeline ?: return "La cámara no está disponible."
        val error = cam.stopRecording()
        if (error != null) {
            updateState(notify = true) {
                it.copy(recording = RecordingPhase.ERROR, recordingError = error)
            }
            return error
        }
        updateState(notify = true) {
            if (it.recording == RecordingPhase.IDLE || it.recording == RecordingPhase.ERROR) {
                it
            } else {
                it.copy(recording = RecordingPhase.STOPPING, recordingError = null)
            }
        }
        return null
    }

    private fun handleRecordingEvent(event: RecordingEvent) {
        if (!sessionStarted) {
            if (event is RecordingEvent.Finalized && event.error == null) {
                app.streamStateStore.update { it.copy(lastRecordingFile = event.path) }
            }
            return
        }

        when (event) {
            is RecordingEvent.Started -> {
                updateState(notify = true) { state ->
                    val next = if (state.recording == RecordingPhase.STOPPING) {
                        RecordingPhase.STOPPING
                    } else {
                        RecordingPhase.RECORDING
                    }
                    state.copy(
                        recording = next,
                        recordingFile = event.path,
                        recordingDurationMs = 0L,
                        recordingError = null,
                    )
                }
            }

            is RecordingEvent.Progress -> {
                val state = app.streamStateStore.state.value
                if (state.recording == RecordingPhase.RECORDING || state.recording == RecordingPhase.PAUSED) {
                    if (abs(event.durationMs - state.recordingDurationMs) >= 150L) {
                        app.streamStateStore.update { it.copy(recordingDurationMs = event.durationMs) }
                        pushStreamState()
                    }
                }
            }

            RecordingEvent.Paused -> {
                val current = app.streamStateStore.state.value.recording
                if (current == RecordingPhase.RECORDING) {
                    updateState(notify = true) { it.copy(recording = RecordingPhase.PAUSED) }
                }
            }

            RecordingEvent.Resumed -> {
                val current = app.streamStateStore.state.value.recording
                if (current == RecordingPhase.PAUSED) {
                    updateState(notify = true) { it.copy(recording = RecordingPhase.RECORDING) }
                }
            }

            is RecordingEvent.Finalized -> {
                if (event.error == null) {
                    updateState(notify = true) {
                        it.copy(
                            recording = RecordingPhase.IDLE,
                            recordingDurationMs = 0L,
                            recordingFile = null,
                            lastRecordingFile = event.path,
                            recordingError = null,
                        )
                    }
                } else {
                    val output = File(event.path)
                    val keepFile = output.exists() && output.length() > 0L
                    updateState(notify = true) {
                        it.copy(
                            recording = RecordingPhase.ERROR,
                            recordingDurationMs = 0L,
                            recordingFile = null,
                            lastRecordingFile = if (keepFile) event.path else it.lastRecordingFile,
                            recordingError = event.error,
                        )
                    }
                }
            }

            is RecordingEvent.Failed -> {
                updateState(notify = true) {
                    it.copy(
                        recording = RecordingPhase.ERROR,
                        recordingDurationMs = 0L,
                        recordingFile = null,
                        recordingError = event.message,
                    )
                }
            }
        }
    }

    private fun updateState(notify: Boolean, transform: (CamXState) -> CamXState) {
        app.streamStateStore.update(transform)
        if (notify && sessionStarted) updateNotification()
        if (sessionStarted) pushStreamState()
        CamXWidgetProvider.requestUpdate(this)
    }

    private fun pushStreamState() {
        pcManager?.pushState()
        wearManager?.pushState()
    }

    private fun acquireLocks() {
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamX:capture").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo adquirir WakeLock parcial", t)
        }
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "CamX:capture").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo adquirir WifiLock", t)
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (t: Throwable) {
            Log.w(TAG, "Error liberando WakeLock", t)
        }
        wakeLock = null
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (t: Throwable) {
            Log.w(TAG, "Error liberando WifiLock", t)
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "CamX captura y transmisión",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Mantiene activa la cámara de CamX en segundo plano."
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val state = app.streamStateStore.state.value
        val status = statusSummary(state)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_camx_notification)
            .setContentTitle("CamX")
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(status))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setColor(0xFF35D0BA.toInt())

        if (state.session == SessionPhase.ACTIVE) {
            builder.addAction(
                0,
                if (state.photoInProgress) "Tomando foto…" else "Tomar foto",
                servicePendingIntent(ACTION_TAKE_PHOTO, 3),
            )
        }
        if (state.recording == RecordingPhase.RECORDING || state.recording == RecordingPhase.PAUSED) {
            builder.addAction(
                0,
                "Detener grabación",
                servicePendingIntent(ACTION_RECORD_STOP, 2),
            )
        }
        builder.addAction(0, "Detener cámara", servicePendingIntent(ACTION_STOP, 1))
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, StreamingService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun statusSummary(state: CamXState): String {
        if (state.session == SessionPhase.STARTING) return "Iniciando cámara…"
        if (state.session == SessionPhase.ERROR) {
            return "Error: ${state.sessionError ?: "la cámara no está disponible"}"
        }
        if (state.session == SessionPhase.IDLE) return "Cámara inactiva"

        val pc = when (state.signaling) {
            SignalingPhase.DISABLED -> if (state.appliedHost.isBlank()) "solo local" else "PC no disponible"
            SignalingPhase.CONNECTING -> "conectando a la PC…"
            SignalingPhase.WAITING_FOR_VIEWER -> "PC conectada, esperando visor"
            SignalingPhase.NEGOTIATING -> "conectando visor…"
            SignalingPhase.STREAMING -> "transmitiendo a la PC"
            SignalingPhase.RECONNECTING -> "buscando PC… (grabación local activa)"
        }

        val recording = when (state.recording) {
            RecordingPhase.STARTING -> "Iniciando grabación…"
            RecordingPhase.RECORDING -> "Grabando en local"
            RecordingPhase.PAUSED -> "Grabación en pausa"
            RecordingPhase.STOPPING -> "Finalizando grabación…"
            RecordingPhase.ERROR -> "Error de grabación"
            RecordingPhase.IDLE -> null
        }

        return if (recording != null) {
            "$recording · $pc"
        } else {
            "Cámara activa · $pc"
        }
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo actualizar la notificación", t)
        }
    }

    private class ServiceLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle
            get() = registry

        fun start() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        fun stop() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
    }
}
