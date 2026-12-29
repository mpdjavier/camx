package com.camx.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.camx.app.CamXState
import com.camx.app.PcSettings
import com.camx.app.RecordingPhase
import com.camx.app.SessionPhase
import com.camx.app.SettingsStore
import com.camx.app.SignalingPhase
import com.camx.app.StreamStateStore
import com.camx.app.ZoomLevels
import com.camx.app.capture.LocalPreviewBridge
import com.camx.app.capture.RecordingStorage
import com.camx.app.diagnosticHints
import com.camx.app.formatDiagnosticsReport
import com.camx.app.normalizeHost
import com.camx.app.service.StreamingService
import java.util.Locale
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CamXScreen(
    settingsStore: SettingsStore,
    stateStore: StreamStateStore,
    previewBridge: LocalPreviewBridge,
) {
    val context = LocalContext.current
    val state by stateStore.state.collectAsStateWithLifecycle()
    val saved by settingsStore.settings.collectAsStateWithLifecycle()
    val recordingTreeUri by settingsStore.recordingTreeUri.collectAsStateWithLifecycle()
    val localViewerEnabled by settingsStore.localViewerEnabled.collectAsStateWithLifecycle()
    val previewError by previewBridge.previewError.collectAsStateWithLifecycle()

    var hostInput by remember(saved.host) { mutableStateOf(saved.host) }
    var portInput by remember(saved.port) { mutableStateOf(saved.port.toString()) }
    var tokenInput by remember(saved.token) { mutableStateOf(saved.token) }
    var fieldsError by remember { mutableStateOf<String?>(null) }
    var fieldsMessage by remember { mutableStateOf<String?>(null) }
    var folderMessage by remember { mutableStateOf<String?>(null) }
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    var showQrScanner by remember { mutableStateOf(false) }
    var showVideosDialog by remember { mutableStateOf(false) }
    var pendingQrAfterPermission by remember { mutableStateOf(false) }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
            settingsStore.setRecordingTreeUri(uri.toString())
            folderMessage = "Carpeta actualizada: ${RecordingStorage.formatFolderLabel(uri.toString())}"
        } catch (t: Throwable) {
            folderMessage = "No se pudo guardar permiso sobre esa carpeta: ${t.message ?: "error"}"
        }
    }

    fun startCameraService() {
        permissionMessage = null
        StreamingService.start(context)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val cameraGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        val wantsQr = pendingQrAfterPermission
        pendingQrAfterPermission = false

        if (cameraGranted) {
            if (wantsQr) {
                showQrScanner = true
                return@rememberLauncherForActivityResult
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                results[Manifest.permission.POST_NOTIFICATIONS] == false
            ) {
                permissionMessage = "Permiso de notificaciones denegado: el sistema podría no mostrar la notificación persistente."
            }
            startCameraService()
        } else {
            permissionMessage = "Sin permiso de cámara no se puede iniciar CamX."
        }
    }

    fun saveConnection(showMessage: Boolean): Boolean {
        val normalized = normalizeHost(hostInput)
        val isFullUrl = normalized.startsWith("http://", ignoreCase = true) ||
            normalized.startsWith("https://", ignoreCase = true)
        val port = portInput.trim().toIntOrNull()
        if (normalized.isNotEmpty()) {
            if (!isFullUrl && (port == null || port !in 1..65535)) {
                fieldsError = "Puerto inválido. Usá un número entre 1 y 65535."
                fieldsMessage = null
                return false
            }
            if (tokenInput.isBlank()) {
                fieldsError = "Ingresá el token que muestra la pantalla de la PC."
                fieldsMessage = null
                return false
            }
        }
        val finalPort = if (isFullUrl) {
            if (normalized.startsWith("https://", ignoreCase = true)) 443 else 80
        } else {
            port ?: 8080
        }
        val candidate = PcSettings(
            host = normalized,
            port = finalPort,
            token = tokenInput.trim(),
        )
        if (normalized.isNotEmpty() && candidate.toSignalingHttpUrl() == null) {
            fieldsError = "Dirección o URL inválida. Revisá el formato."
            fieldsMessage = null
            return false
        }
        settingsStore.save(candidate)
        hostInput = normalized
        portInput = finalPort.toString()
        tokenInput = tokenInput.trim()
        fieldsError = null
        fieldsMessage = if (showMessage) "Conexión guardada." else null
        return true
    }

    fun requestStart() {
        if (!saveConnection(showMessage = false)) return
        val missing = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.CAMERA)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isEmpty()) {
            startCameraService()
        } else {
            pendingQrAfterPermission = false
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    fun requestQrScan() {
        if (state.isSessionRunning) {
            fieldsError = "Detené la transmisión un momento para usar la cámara y escanear el QR."
            fieldsMessage = null
            return
        }
        fieldsError = null
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            showQrScanner = true
        } else {
            pendingQrAfterPermission = true
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
        }
    }

    if (showQrScanner) {
        QrScannerDialog(
            onScanned = { scanned ->
                showQrScanner = false
                settingsStore.save(scanned)
                hostInput = scanned.host
                portInput = scanned.port.toString()
                tokenInput = scanned.token
                fieldsError = null
                fieldsMessage = "Conexión cargada desde QR (${scanned.displayEndpoint})."
            },
            onDismiss = { showQrScanner = false },
        )
    }

    if (showVideosDialog) {
        VideosFolderDialog(
            treeUriString = recordingTreeUri,
            onDismiss = { showVideosDialog = false },
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "CamX",
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "Cámara trasera · grabación local · PC opcional",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (permissionMessage != null) {
                    NoticeCard(permissionMessage.orEmpty())
                }

                SessionCard(
                    state = state,
                    onToggle = {
                        if (state.isSessionRunning) {
                            StreamingService.stop(context)
                        } else {
                            requestStart()
                        }
                    },
                )

                LocalViewerCard(
                    state = state,
                    enabled = localViewerEnabled,
                    previewError = previewError,
                    previewBridge = previewBridge,
                    onEnabledChange = { settingsStore.setLocalViewerEnabled(it) },
                )

                RecordingCard(
                    state = state,
                    recordingTreeUri = recordingTreeUri,
                    folderMessage = folderMessage,
                    onStart = { StreamingService.command(context, StreamingService.ACTION_RECORD_START) },
                    onPause = { StreamingService.command(context, StreamingService.ACTION_RECORD_PAUSE) },
                    onResume = { StreamingService.command(context, StreamingService.ACTION_RECORD_RESUME) },
                    onStop = { StreamingService.command(context, StreamingService.ACTION_RECORD_STOP) },
                    onOpenFolder = { showVideosDialog = true },
                    onPickFolder = {
                        folderMessage = null
                        val initial = recordingTreeUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        folderPickerLauncher.launch(initial)
                    },
                    onResetFolder = {
                        settingsStore.setRecordingTreeUri(null)
                        folderMessage = "Restaurada la carpeta predeterminada."
                    },
                )

                PhotoCard(
                    state = state,
                    onTakePhoto = { StreamingService.takePhoto(context) },
                )

                if (state.session == SessionPhase.ACTIVE) {
                    ZoomCard(
                        state = state,
                        onSetZoom = { ratio -> StreamingService.setZoom(context, ratio) },
                    )
                }

                PcConnectionCard(
                    state = state,
                    saved = saved,
                    hostInput = hostInput,
                    portInput = portInput,
                    tokenInput = tokenInput,
                    fieldsError = fieldsError,
                    fieldsMessage = fieldsMessage,
                    onHostChange = {
                        hostInput = it
                        fieldsError = null
                        fieldsMessage = null
                    },
                    onPortChange = {
                        portInput = it.filter { ch -> ch.isDigit() }.take(5)
                        fieldsError = null
                        fieldsMessage = null
                    },
                    onTokenChange = {
                        tokenInput = it
                        fieldsError = null
                        fieldsMessage = null
                    },
                    onScanQr = { requestQrScan() },
                    onApply = { saveConnection(showMessage = true) },
                    onClearPc = {
                        hostInput = ""
                        portInput = "8080"
                        tokenInput = ""
                        fieldsError = null
                        settingsStore.save(PcSettings())
                        fieldsMessage = "PC desactivada; CamX queda solo local."
                    },
                )

                ConnectionDiagnosticsCard(state = state, saved = saved)

                WidgetCard()

                InfoCard()

                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun SessionCard(
    state: CamXState,
    onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val sessionColor = when (state.session) {
        SessionPhase.ACTIVE -> CamxAccent
        SessionPhase.STARTING -> CamxWarning
        SessionPhase.ERROR -> CamxDanger
        SessionPhase.IDLE -> CamxMuted
    }
    val title = when (state.session) {
        SessionPhase.IDLE -> "Cámara inactiva"
        SessionPhase.STARTING -> "Iniciando cámara…"
        SessionPhase.ACTIVE -> "Cámara activa"
        SessionPhase.ERROR -> "No se pudo iniciar"
    }
    val subtitle = when (state.session) {
        SessionPhase.IDLE -> "Iniciá la transmisión para habilitar la captura y la grabación local."
        SessionPhase.STARTING -> "Preparando el servicio en primer plano."
        SessionPhase.ACTIVE -> "Capturando la cámara trasera. Podés apagar la pantalla."
        SessionPhase.ERROR -> "Revisá los permisos o si otra app está usando la cámara."
    }

    CamxCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(sessionColor)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                Text(subtitle, color = colors.onSurfaceVariant, fontSize = 13.sp)
            }
        }

        if (state.session == SessionPhase.ERROR && !state.sessionError.isNullOrBlank()) {
            Text(state.sessionError.orEmpty(), color = CamxDanger, fontSize = 13.sp)
        }

        Button(
            onClick = onToggle,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.isSessionRunning) colors.errorContainer else colors.primary,
                contentColor = if (state.isSessionRunning) colors.onErrorContainer else colors.onPrimary,
            ),
        ) {
            Text(
                text = when {
                    state.isSessionRunning -> "Detener transmisión"
                    state.session == SessionPhase.ERROR -> "Reintentar inicio"
                    else -> "Iniciar transmisión"
                },
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
            )
        }

        Text(
            text = "Iniciar transmisión enciende la cámara y la deja disponible para la grabación local y para la PC. No empieza a grabar automáticamente.",
            color = colors.onSurfaceVariant,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun LocalViewerCard(
    state: CamXState,
    enabled: Boolean,
    previewError: String?,
    previewBridge: LocalPreviewBridge,
    onEnabledChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    CamxCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Visor de cámara", fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                Text(
                    text = "Muestra en la app lo que captura la cámara. Desactivado por defecto; solo se ve con la app abierta en primer plano y no interrumpe una grabación en curso.",
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp,
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = enabled,
                onCheckedChange = onEnabledChange,
            )
        }

        if (enabled) {
            val active = state.session == SessionPhase.ACTIVE
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                LocalPreviewSurface(
                    previewBridge = previewBridge,
                    modifier = Modifier.fillMaxSize(),
                )
                when {
                    state.session == SessionPhase.STARTING -> ViewerOverlay("Iniciando cámara…")
                    state.session == SessionPhase.IDLE ->
                        ViewerOverlay("Iniciá la transmisión para ver la vista previa.")

                    state.session == SessionPhase.ERROR -> ViewerOverlay("No se pudo iniciar la cámara.")
                    previewError != null -> ViewerOverlay(previewError, isError = true)
                }
                if (active && previewError == null) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color.Black.copy(alpha = 0.62f))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(CamxAccent, CircleShape),
                        )
                        Text(
                            text = "En vivo · Zoom ${formatZoom(state.zoomRatio)}",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            Text(
                text = "El visor comparte el zoom, el encuadre y la cámara de la grabación y las fotos. Se libera automáticamente al salir de la app o apagar la pantalla.",
                color = colors.onSurfaceVariant,
                fontSize = 12.sp,
            )
        }
    }
}

private class PreviewViewHolder {
    var view: PreviewView? = null
}

@Composable
private fun LocalPreviewSurface(
    previewBridge: LocalPreviewBridge,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val holder = remember { PreviewViewHolder() }

    // Libera el visor apenas la Activity deja el primer plano, aunque Compose
    // posponga la recomposición al apagar la pantalla o ir a segundo plano.
    DisposableEffect(lifecycleOwner, previewBridge) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    holder.view?.let { view -> previewBridge.setSurfaceProvider(view.surfaceProvider) }
                }

                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY,
                -> holder.view?.let { view -> previewBridge.clearSurfaceProvider(view.surfaceProvider) }

                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            holder.view?.let { view -> previewBridge.clearSurfaceProvider(view.surfaceProvider) }
        }
    }

    if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                PreviewView(ctx).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }.also { view ->
                    holder.view = view
                    previewBridge.setSurfaceProvider(view.surfaceProvider)
                }
            },
            onRelease = { view ->
                if (holder.view === view) holder.view = null
                previewBridge.clearSurfaceProvider(view.surfaceProvider)
            },
        )
    } else {
        Box(modifier = modifier)
    }
}

@Composable
private fun ViewerOverlay(
    text: String,
    isError: Boolean = false,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (isError) 0.72f else 0.5f))
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (isError) CamxDanger else Color.White,
            fontSize = 13.sp,
            fontWeight = if (isError) FontWeight.Medium else FontWeight.Normal,
            textAlign = TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ZoomCard(
    state: CamXState,
    onSetZoom: (Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val minZoom = state.minZoomRatio
    val maxZoom = state.maxZoomRatio
    val supported = state.hasZoom
    var sliderValue by remember(state.zoomRatio) { mutableFloatStateOf(state.zoomRatio) }

    val presets = remember(minZoom, maxZoom) {
        ZoomLevels.presets(minZoom, maxZoom)
    }

    CamxCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Zoom de cámara", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                Text(
                    text = if (supported) {
                        "Rango ${formatZoom(minZoom)} a ${formatZoom(maxZoom)} · sincronizado con Windows."
                    } else {
                        "Esta cámara no reporta zoom ajustable."
                    },
                    color = colors.onSurfaceVariant,
                    fontSize = 12.sp,
                )
            }
            Text(
                text = formatZoom(sliderValue),
                color = CamxAccent,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
            )
        }

        if (supported) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val step = if (sliderValue <= 2f) 0.25f else 0.5f
                        val next = (sliderValue - step).coerceIn(minZoom, maxZoom)
                        sliderValue = next
                        onSetZoom(next)
                    },
                    enabled = sliderValue > minZoom + 0.01f,
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.size(38.dp),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("−", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }

                Slider(
                    value = sliderValue.coerceIn(minZoom, maxZoom),
                    onValueChange = { next ->
                        sliderValue = next
                        onSetZoom(next)
                    },
                    valueRange = minZoom..maxZoom,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = CamxAccent,
                        activeTrackColor = CamxAccent,
                    ),
                )

                OutlinedButton(
                    onClick = {
                        val step = if (sliderValue < 2f) 0.25f else 0.5f
                        val next = (sliderValue + step).coerceIn(minZoom, maxZoom)
                        sliderValue = next
                        onSetZoom(next)
                    },
                    enabled = sliderValue < maxZoom - 0.01f,
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.size(38.dp),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("+", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
            }

            if (presets.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (preset in presets) {
                        val selected = abs(sliderValue - preset) < 0.08f
                        FilterChip(
                            selected = selected,
                            onClick = {
                                sliderValue = preset
                                onSetZoom(preset)
                            },
                            label = { Text(formatZoom(preset), fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = CamxAccent.copy(alpha = 0.18f),
                                selectedLabelColor = CamxAccent,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingCard(
    state: CamXState,
    recordingTreeUri: String?,
    folderMessage: String?,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onOpenFolder: () -> Unit,
    onPickFolder: () -> Unit,
    onResetFolder: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val phase = state.recording
    val isActive = phase == RecordingPhase.STARTING ||
        phase == RecordingPhase.RECORDING ||
        phase == RecordingPhase.PAUSED ||
        phase == RecordingPhase.STOPPING
    val timerColor = when (phase) {
        RecordingPhase.RECORDING -> CamxAccent
        RecordingPhase.PAUSED -> CamxWarning
        else -> CamxMuted
    }
    val subtitle = when (phase) {
        RecordingPhase.IDLE -> "Sin grabar. La PC también puede iniciar, pausar o detener esta grabación."
        RecordingPhase.STARTING -> "Preparando el archivo MP4…"
        RecordingPhase.RECORDING -> "Grabando en el teléfono (MP4)."
        RecordingPhase.PAUSED -> "Grabación en pausa; el archivo sigue abierto."
        RecordingPhase.STOPPING -> "Finalizando el archivo MP4…"
        RecordingPhase.ERROR -> "La última grabación no terminó correctamente."
    }

    CamxCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Grabación local", fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                Text(subtitle, color = colors.onSurfaceVariant, fontSize = 13.sp)
            }
            if (isActive) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatDuration(state.recordingDurationMs),
                    color = timerColor,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 22.sp,
                )
            }
        }

        if (!state.isSessionRunning) {
            Text(
                text = "Iniciá la transmisión para habilitar la grabación (también podés usar el widget de inicio).",
                color = colors.onSurfaceVariant,
                fontSize = 12.sp,
            )
        }

        when (phase) {
            RecordingPhase.IDLE, RecordingPhase.ERROR -> {
                Button(
                    onClick = onStart,
                    enabled = state.canStartRecording,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = if (phase == RecordingPhase.ERROR) "Reintentar grabación" else "Iniciar grabación",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            RecordingPhase.STARTING -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = CamxWarning,
                    )
                    Text(
                        text = "Iniciando grabación…",
                        modifier = Modifier.weight(1f),
                        color = colors.onSurfaceVariant,
                        fontSize = 13.sp,
                    )
                    OutlinedButton(onClick = onStop) {
                        Text("Detener")
                    }
                }
            }

            RecordingPhase.RECORDING -> {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = onPause,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Pausar")
                    }
                    Button(
                        onClick = onStop,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.errorContainer,
                            contentColor = colors.onErrorContainer,
                        ),
                    ) {
                        Text("Detener")
                    }
                }
            }

            RecordingPhase.PAUSED -> {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Reanudar")
                    }
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Detener")
                    }
                }
            }

            RecordingPhase.STOPPING -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = CamxAccent,
                    )
                    Text(
                        text = "Finalizando grabación…",
                        color = colors.onSurfaceVariant,
                        fontSize = 13.sp,
                    )
                }
            }
        }

        if (!state.recordingError.isNullOrBlank()) {
            Text(state.recordingError.orEmpty(), color = CamxDanger, fontSize = 13.sp)
        }

        val currentFile = state.recordingFile
        val lastFile = state.lastRecordingFile
        if (isActive && !currentFile.isNullOrBlank()) {
            Text(
                text = "Archivo: ${fileName(currentFile)}",
                color = colors.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (!isActive && !lastFile.isNullOrBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Última grabación",
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    text = fileName(lastFile),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                )
                Text(
                    text = lastFile,
                    color = colors.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Carpeta de destino",
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
            )
            Text(
                text = RecordingStorage.formatFolderLabel(recordingTreeUri),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = colors.onSurface,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onOpenFolder,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Abrir carpeta", fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = onPickFolder,
                    enabled = !isActive,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Cambiar carpeta", fontSize = 13.sp)
                }
                if (!recordingTreeUri.isNullOrBlank()) {
                    TextButton(
                        onClick = onResetFolder,
                        enabled = !isActive,
                    ) {
                        Text("Restaurar", fontSize = 12.sp)
                    }
                }
            }
            if (!folderMessage.isNullOrBlank()) {
                Text(folderMessage, color = CamxAccent, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PcConnectionCard(
    state: CamXState,
    saved: PcSettings,
    hostInput: String,
    portInput: String,
    tokenInput: String,
    fieldsError: String?,
    fieldsMessage: String?,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onScanQr: () -> Unit,
    onApply: () -> Unit,
    onClearPc: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val activeSession = state.isSessionRunning
    val inputUsesUrl = hostInput.trim().startsWith("http://", ignoreCase = true) ||
        hostInput.trim().startsWith("https://", ignoreCase = true) ||
        hostInput.trim().startsWith("ws://", ignoreCase = true) ||
        hostInput.trim().startsWith("wss://", ignoreCase = true)

    val pcColor: Color
    val pcTitle: String
    val pcDetail: String
    if (!activeSession) {
        pcColor = CamxMuted
        pcTitle = if (saved.isConfigured) "PC configurada (sin iniciar)" else "PC no configurada"
        pcDetail = if (saved.isConfigured) {
            "Destino: ${saved.displayEndpoint}"
        } else {
            "Solo grabación local. La PC es opcional."
        }
    } else {
        pcColor = when (state.signaling) {
            SignalingPhase.DISABLED -> CamxMuted
            SignalingPhase.CONNECTING, SignalingPhase.RECONNECTING, SignalingPhase.NEGOTIATING -> CamxWarning
            SignalingPhase.WAITING_FOR_VIEWER -> CamxAccent.copy(alpha = 0.75f)
            SignalingPhase.STREAMING -> CamxAccent
        }
        pcTitle = when (state.signaling) {
            SignalingPhase.DISABLED -> if (state.appliedHost.isBlank()) "PC no configurada" else "Transmisión a PC no disponible"
            SignalingPhase.CONNECTING -> "Buscando la PC…"
            SignalingPhase.WAITING_FOR_VIEWER -> "PC conectada; esperando visor"
            SignalingPhase.NEGOTIATING -> "Conectando con el visor…"
            SignalingPhase.STREAMING -> "Transmitiendo en directo"
            SignalingPhase.RECONNECTING -> "PC no disponible; reintentando"
        }
        pcDetail = when {
            state.signaling == SignalingPhase.STREAMING && state.dataChannelOpen ->
                "Video, zoom y control remoto de grabación habilitados."

            state.signaling == SignalingPhase.STREAMING ->
                "Video conectado; abriendo el canal de control…"

            !state.signalingMessage.isNullOrBlank() -> state.signalingMessage.orEmpty()
            else -> "Sin detalles."
        }
    }

    CamxCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Conexión con la PC",
                fontWeight = FontWeight.SemiBold,
                fontSize = 19.sp,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = onScanQr,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text("Escanear QR", fontSize = 13.sp)
            }
        }

        Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.padding(top = 5.dp)) {
                StatusDot(pcColor)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(pcTitle, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(pcDetail, color = colors.onSurfaceVariant, fontSize = 13.sp)
            }
        }

        OutlinedTextField(
            value = hostInput,
            onValueChange = onHostChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("IP local o URL HTTPS del túnel") },
            placeholder = { Text("192.168.1.50 o https://...trycloudflare.com") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
            ),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!inputUsesUrl) {
                OutlinedTextField(
                    value = portInput,
                    onValueChange = onPortChange,
                    modifier = Modifier.width(112.dp),
                    label = { Text("Puerto") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                )
            }
            OutlinedTextField(
                value = tokenInput,
                onValueChange = onTokenChange,
                modifier = Modifier.weight(1f),
                label = { Text("Token") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onApply,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("Aplicar conexión")
            }
            if (saved.host.isNotBlank() || hostInput.isNotBlank() || tokenInput.isNotBlank()) {
                TextButton(onClick = onClearPc) {
                    Text("Quitar PC")
                }
            }
        }

        if (!fieldsError.isNullOrBlank()) {
            Text(fieldsError, color = CamxDanger, fontSize = 12.sp)
        } else if (!fieldsMessage.isNullOrBlank()) {
            Text(fieldsMessage, color = CamxAccent, fontSize = 12.sp)
        }

        Text(
            text = "Para redes distintas, iniciá el túnel (cloudflared) o pegá la URL HTTPS en la página de Windows y escaneá el QR. Los servidores STUN/TURN configurados en la PC se aplican automáticamente.",
            color = colors.onSurfaceVariant,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun ConnectionDiagnosticsCard(
    state: CamXState,
    saved: PcSettings,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val diag = state.diagnostics
    val showLive = state.isSessionRunning || diag.attempts > 0 || state.signaling != SignalingPhase.DISABLED
    val hints = if (showLive) diagnosticHints(state) else emptyList()
    val report = formatDiagnosticsReport(state, saved)
    val endpoint = diag.endpoint.ifBlank { saved.signalingDisplayUrl() }

    CamxCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Diagnóstico de conexión",
                fontWeight = FontWeight.SemiBold,
                fontSize = 19.sp,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("Diagnóstico CamX", report))
                        Toast.makeText(context, "Diagnóstico copiado", Toast.LENGTH_SHORT).show()
                    }
                },
            ) {
                Text("Copiar", fontSize = 13.sp)
            }
        }

        Text(
            text = "Endpoint: ${endpoint.ifBlank { "(no configurado)" }}",
            color = colors.onSurfaceVariant,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )

        if (!state.isSessionRunning && diag.attempts == 0 && state.signaling == SignalingPhase.DISABLED) {
            Text(
                text = "Iniciá la transmisión para ver el diagnóstico en vivo. Si la conexión falla en una red de trabajo, acá se muestra el motivo (token, firewall/aislamiento, TLS, ICE) y qué revisar.",
                color = colors.onSurfaceVariant,
                fontSize = 12.sp,
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = "Señalización: ${state.signaling.name.lowercase()} · WebSocket ${if (diag.signalingOpen) "abierto" else "cerrado"} · intentos ${diag.attempts}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Último resultado: ${diag.lastFailure ?: state.signalingMessage ?: "—"}",
                    color = if (diag.lastFailure != null) CamxWarning else colors.onSurfaceVariant,
                    fontSize = 12.sp,
                )
                if (diag.retryInMs != null) {
                    Text(
                        text = "Próximo reintento: #${diag.retryAttempt} en ${(diag.retryInMs + 999) / 1000} s",
                        color = colors.onSurfaceVariant,
                        fontSize = 12.sp,
                    )
                }
                Text(
                    text = "Candidatos locales: ${diag.localCandidates} (host ${diag.localHost}, srflx ${diag.localSrflx}, relay ${diag.localRelay})",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Candidatos remotos: ${diag.remoteCandidates} (host ${diag.remoteHost}, srflx ${diag.remoteSrflx}, relay ${diag.remoteRelay})",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "ICE: ${diag.iceConnectionState ?: "—"} · recolección ${diag.iceGatheringState ?: "—"} · Peer ${diag.peerConnectionState ?: "—"}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                if (!diag.selectedPair.isNullOrBlank()) {
                    Text(
                        text = "Par ICE: ${diag.selectedPair}",
                        color = colors.onSurfaceVariant,
                        fontSize = 12.sp,
                    )
                }
                if (diag.iceErrors > 0) {
                    Text(
                        text = "Errores ICE: ${diag.iceErrors} · ${diag.lastIceError ?: "—"}",
                        color = CamxWarning,
                        fontSize = 12.sp,
                    )
                }
                Text(
                    text = "Canal de control: ${diag.dataChannelState ?: "—"} (${if (state.dataChannelOpen) "abierto" else "cerrado"})",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                if (!diag.lastEngineError.isNullOrBlank()) {
                    Text(
                        text = "Error WebRTC: ${diag.lastEngineError}",
                        color = CamxDanger,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        if (hints.isNotEmpty()) {
            Text("Qué revisar", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            hints.forEach { hint -> InfoLine(hint) }
        }

        Text(
            text = "También podés ver el diagnóstico del lado de la PC en la tarjeta “Diagnóstico de conexión” de la página web (incluye prueba de puertos, túnel y eventos rechazados).",
            color = colors.onSurfaceVariant,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun PhotoCard(
    state: CamXState,
    onTakePhoto: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val cameraReady = state.session == SessionPhase.ACTIVE
    val canTake = cameraReady && !state.photoInProgress

    CamxCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Fotos silenciosas", fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                Text(
                    text = when {
                        state.photoInProgress -> "Capturando en máxima calidad…"
                        cameraReady -> "JPG calidad 100 · máxima resolución · sin sonido ni flash."
                        else -> "Iniciá la cámara para habilitar las fotos."
                    },
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp,
                )
            }
        }

        if (!state.photoError.isNullOrBlank()) {
            Text(state.photoError.orEmpty(), color = CamxDanger, fontSize = 13.sp)
        }

        Button(
            onClick = onTakePhoto,
            enabled = canTake,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            if (state.photoInProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = colors.onPrimary,
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = if (state.photoInProgress) "Tomando foto…" else "Tomar foto",
                fontWeight = FontWeight.SemiBold,
            )
        }

        val lastPhoto = state.lastPhotoFile
        if (!lastPhoto.isNullOrBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Última foto",
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    text = fileName(lastPhoto),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                )
                Text(
                    text = lastPhoto,
                    color = colors.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
        }

        Text(
            text = "Las fotos se guardan como JPG en la misma carpeta elegida para los videos. El teléfono no emite sonido, vibración ni flash al capturarlas.",
            color = colors.onSurfaceVariant,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun WidgetCard() {
    val colors = MaterialTheme.colorScheme

    CamxCard {
        Text("Widget de inicio", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        Text(
            text = "Mantené pulsada la pantalla de inicio → Widgets → CamX. El widget permite grabar, pausar, detener y tomar una foto con un solo toque, sin abrir la app.",
            color = colors.onSurfaceVariant,
            fontSize = 12.sp,
        )
        Text(
            text = "CamX no usa botones de volumen ni atajos de teclas físicas: la captura se controla desde la app, el widget, la página web de la PC o el reloj Wear OS.",
            color = colors.onSurfaceVariant,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun InfoCard() {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = colors.surfaceVariant.copy(alpha = 0.55f),
        ),
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Cómo funciona", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            InfoLine("La notificación persistente es obligatoria: indica que la cámara está en uso y permite detenerla.")
            InfoLine("Con la pantalla apagada, el servicio en primer plano, el WakeLock parcial y el WifiLock mantienen la captura mientras el sistema no finalice el servicio.")
            InfoLine("La PC es un complemento: si no está, CamX sigue capturando y grabando en el teléfono; si vuelve, reintenta la conexión automáticamente.")
            InfoLine("Por defecto los MP4 y las fotos JPG se guardan en Android/data/com.camx.app/files/Movies/CamX, pero podés elegir otra carpeta desde Grabación local. El MVP graba y transmite video, sin audio.")
            InfoLine("Las fotos se capturan en máxima calidad (JPG 100, resolución máxima, flash apagado) y sin sonido ni vibración. También podés dispararlas desde el widget, la PC o el reloj Wear OS.")
            InfoLine("Reloj Wear OS: instalá la app CamX en el reloj para ver el video en vivo, grabar, pausar, ajustar el zoom y tomar fotos. El reloj se conecta directo con el teléfono por Wear Data Layer y WebRTC, sin PC ni configuración de IP, puerto o token.")
            InfoLine("Para mayor continuidad con la pantalla apagada, configurá CamX como “Sin restricciones” en los ajustes de batería del sistema.")
        }
    }
}

@Composable
private fun InfoLine(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("•", color = CamxAccent, fontWeight = FontWeight.Bold)
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }
}

@Composable
private fun NoticeCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun CamxCard(content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun StatusDot(color: Color) {
    Box(
        modifier = Modifier
            .size(10.dp)
            .background(color = color, shape = CircleShape),
    )
}

private fun formatZoom(ratio: Float): String = ZoomLevels.format(ratio)

private fun formatDuration(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
}

private fun fileName(path: String): String =
    path.substringAfterLast('/').substringAfterLast('\\')
