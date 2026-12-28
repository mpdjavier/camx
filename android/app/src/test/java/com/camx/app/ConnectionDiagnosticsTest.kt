package com.camx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionDiagnosticsTest {

    @Test
    fun candidateParsingExtractsTypeAndAddress() {
        assertEquals(
            "host",
            candidateTypeFromSdp("candidate:1 1 udp 2122260223 192.168.1.10 54321 typ host generation 0"),
        )
        assertEquals(
            "srflx",
            candidateTypeFromSdp("candidate:2 1 udp 1686052607 203.0.113.7 40000 typ srflx raddr 192.168.1.10 rport 54321"),
        )
        assertEquals(
            "relay",
            candidateTypeFromSdp("candidate:3 1 udp 41885439 198.51.100.20 50000 typ relay raddr 203.0.113.7 rport 40000"),
        )
        assertEquals("desconocido", candidateTypeFromSdp("sin tipo"))
        assertEquals("host 192.168.1.10:54321", describeIceCandidate("candidate:1 1 udp 2122260223 192.168.1.10 54321 typ host"))
        assertEquals("desconocido", describeIceCandidate(null))
    }

    @Test
    fun failureDescriptionsClassifyCommonWorkNetworkProblems() {
        assertTrue(describeSignalingFailure(401, null, null).contains("Token rechazado"))
        assertTrue(describeSignalingFailure(404, null, null).contains("/ws no encontrada"))
        assertTrue(describeSignalingFailure(502, null, null).contains("502"))
        assertTrue(describeSignalingFailure(null, "UnknownHostException", "abc.trycloudflare.com").contains("DNS"))
        assertTrue(describeSignalingFailure(null, "SSLHandshakeException", "handshake failed").contains("TLS"))
        assertTrue(describeSignalingFailure(null, "SocketTimeoutException", "failed to connect").contains("Tiempo de espera"))
        assertTrue(describeSignalingFailure(null, "ConnectException", "Connection refused").contains("no está escuchando"))
        assertTrue(
            describeSignalingFailure(null, "ConnectException", "Failed to connect to /192.168.1.50:8080").contains("No se pudo alcanzar"),
        )
        assertEquals("detalle propio", describeSignalingFailure(null, "IOException", "detalle propio"))
        assertEquals("Sin conexión con la PC.", describeSignalingFailure(null, "IOException", ""))
    }

    @Test
    fun disconnectMessagesAreFriendly() {
        assertTrue(describeSignalingDisconnect("Token rechazado (HTTP 401).").contains("Token rechazado por la PC"))
        assertTrue(describeSignalingDisconnect("Ruta /ws no encontrada (HTTP 404): revisá la URL de la PC.").contains("servicio CamX"))
        assertTrue(describeSignalingDisconnect("Tiempo de espera agotado (IP/puerto inalcanzable o firewall).").endsWith("Reintentando…"))
        assertTrue(describeSignalingDisconnect("Otra conexión de CamX reemplazó a este teléfono.").contains("reemplazó"))
    }

    @Test
    fun candidateCountersAndResetPreserveSignalingInfo() {
        var diag = ConnectionDiagnostics(endpoint = "ws://192.168.1.50:8080/ws", attempts = 3, lastFailure = "x")
        diag = diag.withLocalCandidate("host").withLocalCandidate("srflx").withLocalCandidate("relay")
        diag = diag.withRemoteCandidate("host").withRemoteCandidate("relay")
        assertEquals(3, diag.localCandidates)
        assertEquals(1, diag.localHost)
        assertEquals(1, diag.localSrflx)
        assertEquals(1, diag.localRelay)
        assertEquals(2, diag.remoteCandidates)
        assertEquals(1, diag.remoteHost)
        assertEquals(0, diag.remoteSrflx)
        assertEquals(1, diag.remoteRelay)

        diag = diag.copy(selectedPair = "local host ↔ remoto host", iceErrors = 1, dataChannelState = "open")
        val reset = diag.resetPeerInfo()
        assertEquals(0, reset.localCandidates)
        assertEquals(0, reset.remoteCandidates)
        assertEquals(0, reset.iceErrors)
        assertEquals(null, reset.selectedPair)
        assertEquals(null, reset.dataChannelState)
        assertEquals("ws://192.168.1.50:8080/ws", reset.endpoint)
        assertEquals(3, reset.attempts)
        assertEquals("x", reset.lastFailure)
    }

    @Test
    fun hintsExplainTokenNetworkAndWorkNetworkCauses() {
        val settings = PcSettings(host = "192.168.1.50", port = 8080, token = "tok")
        val tokenState = CamXState(
            session = SessionPhase.ACTIVE,
            signaling = SignalingPhase.RECONNECTING,
            appliedHost = settings.host,
            appliedPort = settings.port,
            diagnostics = ConnectionDiagnostics(
                endpoint = settings.signalingDisplayUrl(),
                attempts = 1,
                lastFailure = "Token rechazado (HTTP 401).",
                retryAttempt = 1,
                retryInMs = 1000,
            ),
        )
        assertTrue(diagnosticHints(tokenState).any { it.contains("rechazó el token", ignoreCase = true) })

        val timeoutState = tokenState.copy(
            diagnostics = tokenState.diagnostics.copy(
                lastFailure = "Tiempo de espera agotado (IP/puerto inalcanzable o firewall).",
            ),
        )
        val timeoutHints = diagnosticHints(timeoutState)
        assertTrue(timeoutHints.any { it.contains("redes de trabajo") })
        assertTrue(timeoutHints.any { it.contains("Firewall de Windows") })
        assertTrue(timeoutHints.any { it.contains("Próximo reintento") })

        val iceState = CamXState(
            session = SessionPhase.ACTIVE,
            signaling = SignalingPhase.NEGOTIATING,
            appliedHost = settings.host,
            appliedPort = settings.port,
            diagnostics = ConnectionDiagnostics(
                endpoint = settings.signalingDisplayUrl(),
                attempts = 1,
                signalingOpen = true,
                localCandidates = 1,
                localHost = 1,
                remoteCandidates = 0,
                iceErrors = 1,
                lastIceError = "stun:stun.l.google.com:19302 — timeout (código 701)",
                peerConnectionState = "failed",
            ),
        )
        val iceHints = diagnosticHints(iceState)
        assertTrue(iceHints.any { it.contains("error(es) ICE") })
        assertTrue(iceHints.any { it.contains("candidatos ICE del visor") })
        assertTrue(iceHints.any { it.contains("Solo se generaron candidatos locales") })
        assertTrue(iceHints.any { it.contains("video P2P falló") })

        val streamingState = CamXState(
            session = SessionPhase.ACTIVE,
            signaling = SignalingPhase.STREAMING,
            dataChannelOpen = true,
            appliedHost = settings.host,
            appliedPort = settings.port,
            diagnostics = ConnectionDiagnostics(
                endpoint = settings.signalingDisplayUrl(),
                attempts = 1,
                signalingOpen = true,
                localCandidates = 2,
                localHost = 1,
                localSrflx = 1,
                remoteCandidates = 2,
                remoteHost = 1,
                remoteSrflx = 1,
                peerConnectionState = "connected",
                iceConnectionState = "connected",
                dataChannelState = "open",
            ),
        )
        assertTrue(diagnosticHints(streamingState).any { it.contains("Conexión completa") })
    }

    @Test
    fun reportIncludesCountersAndNeverIncludesToken() {
        val settings = PcSettings(host = "192.168.1.50", port = 8080, token = "token-super-secreto")
        val state = CamXState(
            session = SessionPhase.ACTIVE,
            signaling = SignalingPhase.NEGOTIATING,
            signalingMessage = "Conectando con la PC…",
            appliedHost = settings.host,
            appliedPort = settings.port,
            diagnostics = ConnectionDiagnostics(
                endpoint = settings.signalingDisplayUrl(),
                attempts = 2,
                signalingOpen = true,
                lastFailure = null,
                localCandidates = 1,
                localHost = 1,
                remoteCandidates = 1,
                remoteHost = 1,
                iceConnectionState = "checking",
                iceGatheringState = "gathering",
                peerConnectionState = "connecting",
                selectedPair = "local host 192.168.1.10:54321 ↔ remoto host 192.168.1.50:50000",
                iceErrors = 1,
                lastIceError = "stun:stun.l.google.com:19302 — timeout (código 701)",
                dataChannelState = "connecting",
            ),
        )
        val report = formatDiagnosticsReport(state, settings)
        assertTrue(report.contains("CamX · Diagnóstico de conexión (Android)"))
        assertTrue(report.contains("Endpoint: ws://192.168.1.50:8080/ws?role=publisher"))
        assertFalse(report.contains("token-super-secreto"))
        assertTrue(report.contains("Intentos de conexión: 2"))
        assertTrue(report.contains("Candidatos locales: 1 (host 1, srflx 0, relay 0)"))
        assertTrue(report.contains("Candidatos remotos: 1 (host 1, srflx 0, relay 0)"))
        assertTrue(report.contains("Sugerencias:"))
    }
}
