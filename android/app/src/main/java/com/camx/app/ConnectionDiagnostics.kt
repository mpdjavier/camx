package com.camx.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Estado del diagnóstico de conexión teléfono → PC.
 *
 * Se actualiza desde SignalingClient / WebRtcEngine y se muestra en la app para
 * entender por qué falla la conexión (token, firewall/red aislada, TLS, ICE...).
 */
data class ConnectionDiagnostics(
    val endpoint: String = "",
    val attempts: Int = 0,
    val signalingOpen: Boolean = false,
    val lastAttemptAtMs: Long = 0L,
    val lastConnectedAtMs: Long = 0L,
    val lastFailure: String? = null,
    val retryAttempt: Int = 0,
    val retryInMs: Long? = null,
    val lastEngineError: String? = null,
    val localCandidates: Int = 0,
    val localHost: Int = 0,
    val localSrflx: Int = 0,
    val localRelay: Int = 0,
    val remoteCandidates: Int = 0,
    val remoteHost: Int = 0,
    val remoteSrflx: Int = 0,
    val remoteRelay: Int = 0,
    val iceConnectionState: String? = null,
    val iceGatheringState: String? = null,
    val peerConnectionState: String? = null,
    val selectedPair: String? = null,
    val iceErrors: Int = 0,
    val lastIceError: String? = null,
    val dataChannelState: String? = null,
)

/** Extrae el tipo (host, srflx, prflx, relay) de un candidato ICE en formato SDP. */
fun candidateTypeFromSdp(sdp: String): String {
    val match = Regex("""\btyp\s+([A-Za-z0-9]+)""").find(sdp) ?: return "desconocido"
    return match.groupValues[1].lowercase(Locale.US)
}

/** Resume un candidato ICE para mostrarlo sin volcar todo el SDP. */
fun describeIceCandidate(sdp: String?): String {
    val cleaned = sdp?.trim().orEmpty()
    if (cleaned.isEmpty()) return "desconocido"
    val type = candidateTypeFromSdp(cleaned)
    val parts = cleaned.split(Regex("\\s+"))
    val address = parts.getOrNull(4)
    val port = parts.getOrNull(5)
    return if (!address.isNullOrBlank() && !port.isNullOrBlank()) "$type $address:$port" else type
}

fun ConnectionDiagnostics.withLocalCandidate(type: String): ConnectionDiagnostics = copy(
    localCandidates = localCandidates + 1,
    localHost = localHost + if (type == "host") 1 else 0,
    localSrflx = localSrflx + if (type == "srflx") 1 else 0,
    localRelay = localRelay + if (type == "relay") 1 else 0,
)

fun ConnectionDiagnostics.withRemoteCandidate(type: String): ConnectionDiagnostics = copy(
    remoteCandidates = remoteCandidates + 1,
    remoteHost = remoteHost + if (type == "host") 1 else 0,
    remoteSrflx = remoteSrflx + if (type == "srflx") 1 else 0,
    remoteRelay = remoteRelay + if (type == "relay") 1 else 0,
)

/** Limpia solo lo relativo a la sesión WebRTC, conservando señalización y endpoint. */
fun ConnectionDiagnostics.resetPeerInfo(): ConnectionDiagnostics = copy(
    lastEngineError = null,
    localCandidates = 0,
    localHost = 0,
    localSrflx = 0,
    localRelay = 0,
    remoteCandidates = 0,
    remoteHost = 0,
    remoteSrflx = 0,
    remoteRelay = 0,
    iceConnectionState = null,
    iceGatheringState = null,
    peerConnectionState = null,
    selectedPair = null,
    iceErrors = 0,
    lastIceError = null,
    dataChannelState = null,
)

/**
 * Traduce fallos de OkHttp/WebSocket a un motivo legible para el usuario.
 * Es una función pura para poder testearla sin Android.
 */
fun describeSignalingFailure(responseCode: Int?, throwableName: String?, message: String?): String {
    if (responseCode != null) {
        return when (responseCode) {
            401 -> "Token rechazado (HTTP 401)."
            403 -> "Acceso rechazado (HTTP 403)."
            404 -> "Ruta /ws no encontrada (HTTP 404): revisá la URL de la PC."
            in 500..599 -> "Error del servidor o del túnel (HTTP $responseCode)."
            else -> "Conexión rechazada (HTTP $responseCode)."
        }
    }
    val hay = listOfNotNull(throwableName, message).joinToString(" ").lowercase(Locale.US)
    return when {
        hay.contains("unknownhost") ||
            hay.contains("unable to resolve host") ||
            hay.contains("nodename nor servname") ->
            "No se encontró el servidor (DNS): revisá la URL."

        hay.contains("ssl") || hay.contains("certificate") || hay.contains("handshake") ->
            "Fallo de TLS/certificado (posible proxy corporativo)."

        hay.contains("timeout") || hay.contains("timed out") ->
            "Tiempo de espera agotado (IP/puerto inalcanzable o firewall)."

        hay.contains("refused") ->
            "Conexión rechazada: la PC no está escuchando en ese puerto."

        hay.contains("failed to connect") ||
            hay.contains("connectexception") ||
            hay.contains("unreachable") ||
            hay.contains("no route") ->
            "No se pudo alcanzar la PC (red distinta, aislamiento de Wi-Fi o firewall)."

        hay.contains("canceled") || hay.contains("cancelled") ->
            "Conexión cancelada antes de completarse."

        !message.isNullOrBlank() -> message.trim()
        else -> "Sin conexión con la PC."
    }
}

/** Mensaje corto para la tarjeta de conexión cuando se cae el WebSocket. */
fun describeSignalingDisconnect(reason: String): String = when {
    reason.contains("401") -> "Token rechazado por la PC; reintentando…"
    reason.contains("404") -> "La PC no tiene el servicio CamX en esa URL; reintentando…"
    reason.contains("reemplaz", ignoreCase = true) -> "Otra conexión de CamX reemplazó a este teléfono; reintentando…"
    reason.startsWith("Sin conexión") || reason.startsWith("No se pudo") ||
        reason.startsWith("Tiempo de espera") || reason.startsWith("La PC cerró") ->
        "$reason Reintentando…"
    else -> "Sin conexión con la PC: $reason Reintentando…"
}

/** Sugerencias concretas según la fase y el diagnóstico actual. */
fun diagnosticHints(state: CamXState): List<String> {
    val diag = state.diagnostics
    val configured = state.appliedHost.isNotBlank() || diag.endpoint.isNotBlank() || state.signaling != SignalingPhase.DISABLED
    if (!configured) {
        return listOf("Configurá la IP/URL y el token de la PC y tocá “Aplicar conexión”.")
    }

    val hints = mutableListOf<String>()
    val failure = diag.lastFailure ?: state.signalingMessage.orEmpty()
    val phase = state.signaling

    when (phase) {
        SignalingPhase.DISABLED -> {
            if (state.appliedHost.isNotBlank()) {
                hints += "La transmisión a la PC no está disponible; la grabación local sigue funcionando."
            }
        }

        SignalingPhase.CONNECTING, SignalingPhase.RECONNECTING -> {
            when {
                failure.contains("401") || failure.contains("Token rechazado", ignoreCase = true) ->
                    hints += "El servidor rechazó el token: escaneá el QR actual o pegá el token que muestra la PC."

                failure.contains("404") || failure.contains("/ws no encontrada", ignoreCase = true) ->
                    hints += "La URL no apunta al WebSocket de CamX: usá solo la IP o la URL base del túnel, sin /ws ni rutas extra."

                failure.contains("DNS", ignoreCase = true) ->
                    hints += "No se pudo resolver el nombre de la PC/túnel: revisá que la URL esté bien escrita y que el teléfono tenga Internet."

                failure.contains("TLS", ignoreCase = true) || failure.contains("certificado", ignoreCase = true) ||
                    failure.contains("proxy corporativo", ignoreCase = true) ->
                    hints += "La red puede estar interceptando HTTPS: probá con datos móviles u otro túnel; revisá el proxy/Wi-Fi corporativo."

                failure.contains("Tiempo de espera", ignoreCase = true) ||
                    failure.contains("No se pudo alcanzar", ignoreCase = true) ||
                    failure.contains("no está escuchando", ignoreCase = true) ||
                    failure.contains("No se pudo conectar", ignoreCase = true) ||
                    failure.contains("Sin conexión", ignoreCase = true) ->
                    hints += "El teléfono no llega a la PC. En redes de trabajo suele haber aislamiento de clientes o firewall: verificá que estén en la misma red, permití Node.js en el Firewall de Windows, o iniciá el túnel en la PC y escaneá el QR remoto."
            }
            if (diag.retryInMs != null) {
                hints += "Próximo reintento automático #${diag.retryAttempt} en ${(diag.retryInMs + 999) / 1000} s."
            }
        }

        SignalingPhase.WAITING_FOR_VIEWER -> {
            if (diag.signalingOpen) {
                hints += "La PC ya aceptó la conexión del teléfono. Abrí la página de la PC (http://localhost:puerto en Windows) o el visor del reloj para iniciar el video."
            }
        }

        SignalingPhase.NEGOTIATING, SignalingPhase.STREAMING -> {
            if (!diag.lastEngineError.isNullOrBlank()) {
                hints += "Error de WebRTC: ${diag.lastEngineError}"
            }
            if (diag.iceErrors > 0) {
                val detail = diag.lastIceError?.let { ": $it" } ?: ""
                hints += "Hubo ${diag.iceErrors} error(es) ICE$detail. Revisá que la red permita UDP o configurá TURN en la PC."
            }
            if (diag.remoteCandidates == 0 && phase == SignalingPhase.NEGOTIATING) {
                hints += "Todavía no llegaron candidatos ICE del visor. Si persiste, pulsá Reconectar en la PC o reabrí la página."
            }
            if (diag.localCandidates > 0 && diag.localSrflx == 0 && diag.localRelay == 0) {
                hints += "Solo se generaron candidatos locales (host): sin STUN/TURN el video no atraviesa redes distintas ni Wi-Fi con aislamiento."
            }
            val peer = diag.peerConnectionState?.lowercase(Locale.US).orEmpty()
            val ice = diag.iceConnectionState?.lowercase(Locale.US).orEmpty()
            if (peer == "failed" || peer == "disconnected" || ice == "failed" || ice == "disconnected") {
                hints += "La señalización funciona pero el video P2P falló: en la PC activá STUN o cargá un servidor TURN y guardá la configuración; en redes de trabajo suele ser necesario TURN."
            }
            if (phase == SignalingPhase.STREAMING) {
                hints += if (state.dataChannelOpen) {
                    "Conexión completa: video y control remoto activos."
                } else {
                    "El video está activo pero el canal de control aún no abrió; esperá unos segundos."
                }
            }
        }
    }
    return hints
}

/** Texto completo para copiar/compartir desde el teléfono. */
fun formatDiagnosticsReport(state: CamXState, settings: PcSettings): String {
    val diag = state.diagnostics
    val endpoint = diag.endpoint.ifBlank { settings.signalingDisplayUrl() }
    val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    return buildString {
        appendLine("CamX · Diagnóstico de conexión (Android)")
        appendLine("Generado: $now")
        appendLine("Fase: ${state.signaling.name.lowercase(Locale.US)}")
        appendLine("Endpoint: ${endpoint.ifBlank { "(no configurado)" }}")
        appendLine("Mensaje: ${state.signalingMessage ?: "-"}")
        appendLine("Intentos de conexión: ${diag.attempts}")
        appendLine("WebSocket abierto: ${if (diag.signalingOpen) "sí" else "no"}")
        appendLine("Último error de conexión: ${diag.lastFailure ?: "ninguno"}")
        if (diag.retryInMs != null) {
            appendLine("Próximo reintento: #${diag.retryAttempt} en ${diag.retryInMs} ms")
        }
        appendLine(
            "Candidatos locales: ${diag.localCandidates} (host ${diag.localHost}, srflx ${diag.localSrflx}, relay ${diag.localRelay})",
        )
        appendLine(
            "Candidatos remotos: ${diag.remoteCandidates} (host ${diag.remoteHost}, srflx ${diag.remoteSrflx}, relay ${diag.remoteRelay})",
        )
        appendLine("ICE conexión: ${diag.iceConnectionState ?: "-"} · recolección: ${diag.iceGatheringState ?: "-"}")
        appendLine("PeerConnection: ${diag.peerConnectionState ?: "-"}")
        appendLine("Par seleccionado: ${diag.selectedPair ?: "-"}")
        appendLine("Errores ICE: ${diag.iceErrors}${diag.lastIceError?.let { " · último: $it" } ?: ""}")
        appendLine(
            "DataChannel: ${diag.dataChannelState ?: "-"} (abierto: ${if (state.dataChannelOpen) "sí" else "no"})",
        )
        if (!diag.lastEngineError.isNullOrBlank()) {
            appendLine("Último error WebRTC: ${diag.lastEngineError}")
        }
        val hints = diagnosticHints(state)
        if (hints.isNotEmpty()) {
            appendLine("Sugerencias:")
            for (hint in hints) appendLine(" - $hint")
        }
    }.trimEnd()
}
