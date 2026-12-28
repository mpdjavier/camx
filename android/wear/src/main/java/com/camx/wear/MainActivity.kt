package com.camx.wear

import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

private val Teal = Color(0xFF35D0BA)
private val LiveRed = Color(0xFFFF5A5F)
private val WarnAmber = Color(0xFFFFC857)
private val MutedInk = Color(0xFF9AA6B2)
private val LightInk = Color(0xFFE6EAF0)
private val FieldBg = Color(0xFF161B22)
private val FieldBorder = Color(0xFF2A3340)
private val ButtonDark = Color(0xFF1B2430)
private val DangerRed = Color(0xFFB3261E)

private val WearColorScheme = darkColorScheme(
    primary = Teal,
    onPrimary = Color(0xFF00201C),
    background = Color.Black,
    onBackground = LightInk,
    surface = Color(0xFF0E1116),
    onSurface = LightInk,
    surfaceVariant = FieldBg,
    onSurfaceVariant = MutedInk,
    outline = FieldBorder,
    error = LiveRed,
    onError = Color(0xFF2A0505),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val app = application as WearApp
        setContent {
            MaterialTheme(colorScheme = WearColorScheme) {
                WearRoot(app)
            }
        }
    }
}

@Composable
private fun WearRoot(app: WearApp) {
    val viewerState by app.viewerClient.state.collectAsStateWithLifecycle()
    val client = app.viewerClient

    // Enlace directo con el teléfono: sin configuración de PC ni ajustes.
    DisposableEffect(Unit) {
        client.connect()
        onDispose { client.disconnect() }
    }

    ViewerScreen(
        client = client,
        state = viewerState,
        onReconnect = { client.requestNewSession() },
    )
}

// ---------------------------------------------------------------------------
// Visor
// ---------------------------------------------------------------------------

@Composable
private fun ViewerScreen(
    client: WearViewerClient,
    state: WearViewerState,
    onReconnect: () -> Unit,
) {
    val control = state.control

    var nowMs by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = SystemClock.elapsedRealtime()
            delay(500)
        }
    }

    // Aviso temporal cuando el teléfono confirma una foto nueva.
    var photoNotice by remember { mutableStateOf<String?>(null) }
    var lastSeenPhoto by remember { mutableStateOf<String?>(null) }
    var photoBaselineSet by remember { mutableStateOf(false) }
    LaunchedEffect(control.lastPhotoFile, control.cameraActive) {
        val file = control.lastPhotoFile
        if (!photoBaselineSet) {
            if (file != null || control.cameraActive) {
                lastSeenPhoto = file
                photoBaselineSet = true
            }
            return@LaunchedEffect
        }
        if (file != null && file != lastSeenPhoto) {
            lastSeenPhoto = file
            photoNotice = "Foto guardada: ${photoFileName(file)}"
        } else if (file == null) {
            lastSeenPhoto = null
        }
    }
    LaunchedEffect(photoNotice) {
        if (photoNotice != null) {
            delay(3500)
            photoNotice = null
        }
    }

    // Errores descartados por el usuario (el teléfono puede reenviarlos en su
    // próximo recording.state; no se vuelven a mostrar si son el mismo texto).
    var dismissedErrors by remember { mutableStateOf(setOf<String>()) }
    val commandError = state.commandError
    val photoError = control.photoError
    val recordingError = if (control.recordingState == "error") control.recordingError else null
    val rawError = commandError ?: photoError ?: recordingError
    val visibleError = rawError?.takeIf { it.isNotBlank() && it !in dismissedErrors }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                SurfaceViewRenderer(ctx).apply {
                    init(client.eglContext, null)
                    setEnableHardwareScaler(true)
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    setMirror(false)
                    client.attachRenderer(this)
                }
            },
            onRelease = { renderer ->
                client.detachRenderer(renderer)
                try {
                    renderer.release()
                } catch (_: Throwable) {
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Tocar el video muestra u oculta los controles.
        Box(
            modifier = Modifier
                .matchParentSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { client.toggleControls() },
        )

        TopStatus(
            state = state,
            nowMs = nowMs,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 14.dp, start = 14.dp, end = 14.dp),
        )

        if (state.phase != WearConnectionPhase.STREAMING) {
            CenterStatus(
                state = state,
                onRetry = { client.requestNewSession() },
                onReconnect = onReconnect,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 30.dp),
            )
        }

        if (state.controlOpen) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = 0.6f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { client.setControlsOpen(false) },
            )
            ControlsOverlay(
                state = state,
                client = client,
                onReconnect = onReconnect,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 26.dp, vertical = 28.dp),
            )
        }

        val bannerText = visibleError ?: photoNotice
        if (!bannerText.isNullOrBlank()) {
            FeedbackBanner(
                text = bannerText,
                isError = visibleError != null,
                onClick = {
                    if (!visibleError.isNullOrBlank()) {
                        if (!commandError.isNullOrBlank()) {
                            client.clearCommandError()
                        }
                        if (!photoError.isNullOrBlank() || !recordingError.isNullOrBlank()) {
                            dismissedErrors = dismissedErrors + visibleError
                        }
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            )
        }
    }
}

private fun statusVisual(state: WearViewerState, nowMs: Long): Pair<Color, String> {
    val control = state.control
    return when (state.phase) {
        WearConnectionPhase.STREAMING -> when (control.recordingState) {
            "recording" -> LiveRed to "REC ${formatWearDuration(wearLiveDurationMs(control, nowMs))}"
            "paused" -> WarnAmber to "PAUSA ${formatWearDuration(control.durationMs)}"
            "starting" -> WarnAmber to "Iniciando grabación…"
            "stopping" -> WarnAmber to "Deteniendo grabación…"
            "error" -> LiveRed to "Error de grabación"
            else -> Teal to if (control.cameraActive) "EN VIVO" else "Cámara inactiva"
        }

        WearConnectionPhase.CONNECTING -> WarnAmber to "Conectando…"
        WearConnectionPhase.WAITING_PUBLISHER -> WarnAmber to "Esperando al teléfono…"
        WearConnectionPhase.NEGOTIATING -> WarnAmber to "Conectando video…"
        WearConnectionPhase.REPLACED -> LiveRed to "Sesión reemplazada"
        WearConnectionPhase.ERROR -> LiveRed to "Sin conexión"
        WearConnectionPhase.IDLE -> MutedInk to "Desconectado"
    }
}

@Composable
private fun TopStatus(state: WearViewerState, nowMs: Long, modifier: Modifier = Modifier) {
    val (dotColor, label) = statusVisual(state, nowMs)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = Color(0xB3000000),
        contentColor = LightInk,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(Modifier.size(6.dp).background(dotColor, CircleShape))
            Text(
                text = label,
                color = LightInk,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CenterStatus(
    state: WearViewerState,
    onRetry: () -> Unit,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (state.phase != WearConnectionPhase.REPLACED) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = colors.primary,
                strokeWidth = 2.dp,
            )
        }
        val title = when (state.phase) {
            WearConnectionPhase.CONNECTING -> "Conectando con el teléfono…"
            WearConnectionPhase.WAITING_PUBLISHER -> "Esperando al teléfono…"
            WearConnectionPhase.NEGOTIATING -> "Preparando el video…"
            WearConnectionPhase.REPLACED -> "Sesión reemplazada"
            WearConnectionPhase.ERROR -> "No se pudo conectar"
            WearConnectionPhase.STREAMING -> ""
            WearConnectionPhase.IDLE -> "Sin conexión"
        }
        Text(
            text = title,
            color = colors.onSurface,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        if (state.message.isNotBlank()) {
            Text(
                text = state.message,
                color = colors.onSurfaceVariant,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                textAlign = TextAlign.Center,
            )
        }
        if (state.phase != WearConnectionPhase.STREAMING) {
            WearDiagnosticsBlock(state.diagnostics)
        }
        when (state.phase) {
            WearConnectionPhase.REPLACED -> {
                Button(
                    onClick = onReconnect,
                    modifier = Modifier.height(34.dp),
                    shape = RoundedCornerShape(17.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                ) {
                    Text("Reconectar", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            WearConnectionPhase.CONNECTING,
            WearConnectionPhase.ERROR,
            WearConnectionPhase.WAITING_PUBLISHER,
            WearConnectionPhase.NEGOTIATING,
            -> {
                OutlinedButton(
                    onClick = onRetry,
                    modifier = Modifier.height(32.dp),
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    border = BorderStroke(1.dp, FieldBorder),
                ) {
                    Text(
                        text = if (state.phase == WearConnectionPhase.CONNECTING) "Reconectar" else "Reintentar",
                        fontSize = 11.sp,
                        color = colors.onSurface,
                    )
                }
            }

            else -> Unit
        }
    }
}

@Composable
private fun WearDiagnosticsBlock(diagnostics: WearLinkDiagnostics) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color(0x99000000),
        border = BorderStroke(1.dp, FieldBorder),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            val lineColor = Color(0xFFB8C2CC)
            DiagnosticLine(diagnostics.playServicesLabel, lineColor)
            DiagnosticLine(diagnostics.nodeLabel, lineColor)
            DiagnosticLine(diagnostics.helloLabel, lineColor)
            DiagnosticLine(diagnostics.receivedLabel, lineColor)
            val error = diagnostics.errorLabel
            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    color = WarnAmber,
                    fontSize = 8.sp,
                    lineHeight = 9.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DiagnosticLine(text: String, color: Color) {
    Text(
        text = text,
        color = color,
        fontSize = 8.sp,
        lineHeight = 9.sp,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ControlsOverlay(
    state: WearViewerState,
    client: WearViewerClient,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val control = state.control
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        when (control.recordingState) {
            "starting", "stopping" -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        color = colors.primary,
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = if (control.recordingState == "starting") "Iniciando grabación…" else "Deteniendo grabación…",
                        color = colors.onSurface,
                        fontSize = 11.sp,
                    )
                }
            }

            "recording" -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OverlayButton(text = "Pausar", modifier = Modifier.weight(1f)) {
                        client.pauseRecording()
                    }
                    OverlayButton(text = "Detener", modifier = Modifier.weight(1f), danger = true) {
                        client.stopRecording()
                    }
                }
            }

            "paused" -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OverlayButton(text = "Seguir", modifier = Modifier.weight(1f)) {
                        client.resumeRecording()
                    }
                    OverlayButton(text = "Detener", modifier = Modifier.weight(1f), danger = true) {
                        client.stopRecording()
                    }
                }
            }

            else -> {
                OverlayButton(
                    text = "Grabar",
                    modifier = Modifier.fillMaxWidth(),
                    primary = true,
                    enabled = control.canStart,
                ) {
                    client.startRecording()
                }
            }
        }

        OverlayButton(
            text = if (control.photoInProgress) "Tomando foto…" else "Tomar foto",
            modifier = Modifier.fillMaxWidth(),
            enabled = control.canTakePhoto,
        ) {
            client.takePhoto()
        }

        if (control.canZoom) {
            val span = control.zoomMax - control.zoomMin
            val step = (span / 8f).coerceAtLeast(0.1f)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SmallZoomButton(
                    label = "−",
                    enabled = control.zoomRatio > control.zoomMin + 0.001f,
                ) {
                    client.setZoom(control.zoomRatio - step)
                }
                Text(
                    text = formatWearZoom(control.zoomRatio),
                    color = colors.onSurface,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                SmallZoomButton(
                    label = "+",
                    enabled = control.zoomRatio < control.zoomMax - 0.001f,
                ) {
                    client.setZoom(control.zoomRatio + step)
                }
            }
        } else if (control.cameraActive) {
            Text(
                text = "Zoom no disponible en esta cámara",
                color = colors.onSurfaceVariant,
                fontSize = 10.sp,
                textAlign = TextAlign.Center,
            )
        }

        TextButton(
            onClick = onReconnect,
            modifier = Modifier.height(30.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
        ) {
            Text("Reconectar", color = colors.primary, fontSize = 11.sp)
        }
    }
}

@Composable
private fun OverlayButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val container = when {
        danger -> DangerRed
        primary -> Teal
        else -> ButtonDark
    }
    val content = if (primary && !danger) Color(0xFF00201C) else LightInk
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(36.dp),
        shape = RoundedCornerShape(18.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = container.copy(alpha = 0.32f),
            disabledContentColor = content.copy(alpha = 0.55f),
        ),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallZoomButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(34.dp),
        shape = CircleShape,
        contentPadding = PaddingValues(0.dp),
        border = BorderStroke(1.dp, if (enabled) FieldBorder else Color(0xFF1B2430)),
    ) {
        Text(
            text = label,
            color = if (enabled) LightInk else Color(0xFF596470),
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun FeedbackBanner(
    text: String,
    isError: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (isError) Color(0xF0B3261E) else Color(0xF00E3B36))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = text,
            color = Color(0xFFF2F5F7),
            fontSize = 10.sp,
            lineHeight = 12.sp,
            textAlign = TextAlign.Center,
            maxLines = 3,
        )
    }
}
