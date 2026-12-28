package com.camx.wear

import org.json.JSONObject
import java.util.Locale

enum class WearConnectionPhase {
    IDLE,
    CONNECTING,
    WAITING_PUBLISHER,
    NEGOTIATING,
    STREAMING,
    REPLACED,
    ERROR,
}

/**
 * Estado que el teléfono envía por el DataChannel "control" (mensaje
 * recording.state): grabación local, zoom y foto silenciosa.
 */
data class WearControlState(
    val cameraActive: Boolean = false,
    val recordingState: String = "idle",
    val durationMs: Long = 0L,
    val recordingFile: String? = null,
    val recordingError: String? = null,
    val zoomRatio: Float = 1f,
    val zoomMin: Float = 1f,
    val zoomMax: Float = 1f,
    val photoInProgress: Boolean = false,
    val lastPhotoFile: String? = null,
    val photoError: String? = null,
    val updatedAtMs: Long = 0L,
) {
    val canStart: Boolean
        get() = cameraActive && (recordingState == "idle" || recordingState == "error")

    val canPause: Boolean
        get() = cameraActive && recordingState == "recording"

    val canResume: Boolean
        get() = cameraActive && recordingState == "paused"

    val canStop: Boolean
        get() = cameraActive && (recordingState == "recording" || recordingState == "paused")

    val canTakePhoto: Boolean
        get() = cameraActive && !photoInProgress

    val canZoom: Boolean
        get() = cameraActive && zoomMax > zoomMin + 0.001f
}

/**
 * Diagnóstico visible del enlace reloj → teléfono. Permite saber si el
 * problema está en Google Play Services, en encontrar el nodo del teléfono
 * por Wear Data Layer, en el envío del saludo o en la respuesta del teléfono.
 */
data class WearLinkDiagnostics(
    val playServicesOk: Boolean = false,
    val playServicesLabel: String = "GMS: comprobando…",
    val nodeLabel: String = "Teléfono: buscando nodo…",
    val helloLabel: String = "Saludo: sin enviar",
    val receivedLabel: String = "Recibido: —",
    val errorLabel: String? = null,
)

data class WearViewerState(
    val phase: WearConnectionPhase = WearConnectionPhase.IDLE,
    val message: String = "",
    val control: WearControlState = WearControlState(),
    val controlOpen: Boolean = false,
    val commandError: String? = null,
    val diagnostics: WearLinkDiagnostics = WearLinkDiagnostics(),
)

internal fun nodeDiagnosticLabel(status: WearTransportStatus): String {
    if (!status.playServicesOk) return "Teléfono: Data Layer no disponible"
    val node = status.nodeId
    return when {
        !node.isNullOrBlank() -> {
            val source = when {
                status.nodeSource?.startsWith("capacidad") == true -> " (cap.)"
                status.nodeSource == "nodos conectados" -> " (conect.)"
                status.nodeSource == "remitente" -> " (rem.)"
                else -> ""
            }
            "Teléfono: nodo …${node.takeLast(6)}$source"
        }
        status.connectedNodeCount != null -> "Teléfono: sin nodo (${status.connectedNodeCount})"
        status.capabilityNodeCount == 0 -> "Teléfono: sin nodo (capacidad vacía)"
        else -> "Teléfono: buscando nodo…"
    }
}

internal fun formatReceivedSummary(counts: Map<String, Int>): String {
    if (counts.isEmpty()) return "Recibido: —"
    val parts = counts.entries.joinToString(" ") { (type, count) ->
        val short = if (type == "candidate") "cand" else type
        if (count > 1) "$short×$count" else short
    }
    return "Recibido: $parts"
}

internal fun shortDiagnosticError(error: String): String =
    error.replace(Regex("\\s+"), " ").trim().take(90)

/**
 * Interpreta un mensaje recording.state del teléfono. Un estado de grabación
 * desconocido se trata como error para que el reloj no muestre controles que no
 * corresponden. [nowElapsedMs] es la base monotónica local para extrapolar el
 * contador mientras la grabación sigue activa.
 */
fun parseControlStateMessage(json: JSONObject, nowElapsedMs: Long = 0L): WearControlState {
    val rawState = json.optString("state", "idle").lowercase(Locale.US)
    val recordingState = when (rawState) {
        "idle", "starting", "recording", "paused", "stopping", "error" -> rawState
        else -> "error"
    }

    val zoom = json.optJSONObject("zoom")
    val zoomMin = (finiteOrNull(zoom, "min") ?: 1.0).coerceAtLeast(0.1)
    val zoomMax = (finiteOrNull(zoom, "max") ?: zoomMin).coerceAtLeast(zoomMin)
    val zoomRatio = (finiteOrNull(zoom, "ratio") ?: zoomMin).coerceIn(zoomMin, zoomMax)

    val photo = json.optJSONObject("photo")
    return WearControlState(
        cameraActive = json.optBoolean("cameraActive", false),
        recordingState = recordingState,
        durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
        recordingFile = jsonTextOrNull(json, "file"),
        recordingError = jsonTextOrNull(json, "error"),
        zoomRatio = zoomRatio.toFloat(),
        zoomMin = zoomMin.toFloat(),
        zoomMax = zoomMax.toFloat(),
        photoInProgress = photo?.optBoolean("inProgress", false) ?: false,
        lastPhotoFile = jsonTextOrNull(photo, "file"),
        photoError = jsonTextOrNull(photo, "error"),
        updatedAtMs = nowElapsedMs,
    )
}

/**
 * Contador de grabación para la esfera: el teléfono envía durationMs
 * periódicamente; entre mensajes se extrapola con el reloj local si sigue
 * grabando. En pausa o detenida queda fijo en el último valor recibido.
 */
fun wearLiveDurationMs(control: WearControlState, nowElapsedMs: Long): Long {
    val base = control.durationMs.coerceAtLeast(0L)
    if (control.recordingState != "recording") return base
    if (control.updatedAtMs <= 0L) return base
    val elapsed = (nowElapsedMs - control.updatedAtMs).coerceAtLeast(0L)
    return base + elapsed
}

fun formatWearDuration(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

fun formatWearZoom(ratio: Float): String {
    val safe = if (ratio.isFinite() && ratio > 0f) ratio else 1f
    return String.format(Locale.US, "%.1fx", safe)
}

/** Nombre visible de una foto guardada en el teléfono (ruta local o de carpeta). */
fun photoFileName(path: String): String =
    path.substringAfterLast('/').substringAfterLast('\\').ifBlank { path }

internal fun jsonTextOrNull(json: JSONObject?, key: String): String? {
    if (json == null) return null
    val value = json.opt(key) ?: return null
    if (value === JSONObject.NULL) return null
    return value.toString().trim().ifEmpty { null }
}

/**
 * Texto crudo de un campo JSON, sin recortar. Se usa para SDP: WebRTC exige
 * que la última línea termine en '\n' y `.trim()` rompe el parseo. Además
 * evita que `optString` convierta el JSON `null` en el texto "null".
 */
internal fun jsonRawTextOrNull(json: JSONObject?, key: String): String? {
    if (json == null) return null
    val value = json.opt(key) ?: return null
    if (value === JSONObject.NULL) return null
    return value.toString().ifEmpty { null }
}

/** Valida mínimamente un SDP antes de pasarlo a WebRTC. */
internal fun isUsableSdp(sdp: String?): Boolean =
    sdp != null && sdp.startsWith("v=0") && sdp.contains("\nm=")

private fun finiteOrNull(json: JSONObject?, key: String): Double? {
    if (json == null) return null
    val value = json.opt(key) ?: return null
    if (value === JSONObject.NULL) return null
    val number = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    } ?: return null
    return if (number.isFinite()) number else null
}
