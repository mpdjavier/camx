package com.camx.wear

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearLinkParseTest {

    @Test
    fun parseIceServersAcceptsSingleUrlAndUrlArray() {
        val array = JSONArray()
            .put(JSONObject().put("urls", "stun:stun.l.google.com:19302"))
            .put(JSONObject().put("urls", JSONArray().put("stun:a.example:3478").put("stun:b.example:3478")))
        val servers = parseIceServers(array)
        assertEquals(2, servers.size)
        val first = servers[0]
        val second = servers[1]
        assertEquals(listOf("stun:stun.l.google.com:19302"), first.urls)
        assertEquals(listOf("stun:a.example:3478", "stun:b.example:3478"), second.urls)
        assertTrue(first.username.isNullOrEmpty())
        assertTrue(second.username.isNullOrEmpty())
    }

    @Test
    fun parseIceServersKeepsTurnCredentialsAndSkipsEmptyEntries() {
        val array = JSONArray()
            .put(JSONObject().put("urls", " "))
            .put(JSONObject())
            .put(
                JSONObject()
                    .put("urls", "turn:turn.example:3478?transport=udp")
                    .put("username", "user")
                    .put("credential", "secret"),
            )
        val servers = parseIceServers(array)
        assertEquals(1, servers.size)
        assertEquals(listOf("turn:turn.example:3478?transport=udp"), servers[0].urls)
        assertEquals("user", servers[0].username)
        assertEquals("secret", servers[0].password)
        assertTrue(parseIceServers(null).isEmpty())
        assertTrue(parseIceServers(JSONArray()).isEmpty())
    }

    @Test
    fun nodeDiagnosticLabelExplainsPlayServicesAndPhoneNode() {
        assertEquals(
            "Teléfono: Data Layer no disponible",
            nodeDiagnosticLabel(
                WearTransportStatus(playServicesOk = false, playServicesLabel = "GMS: no instalado"),
            ),
        )
        assertEquals(
            "Teléfono: nodo …abcdef (cap.)",
            nodeDiagnosticLabel(
                WearTransportStatus(
                    playServicesOk = true,
                    playServicesLabel = "GMS: OK",
                    nodeId = "node-abcdef",
                    nodeSource = "capacidad, cercano",
                ),
            ),
        )
        assertEquals(
            "Teléfono: nodo …123456 (conect.)",
            nodeDiagnosticLabel(
                WearTransportStatus(
                    playServicesOk = true,
                    playServicesLabel = "GMS: OK",
                    nodeId = "phone-123456",
                    nodeSource = "nodos conectados",
                ),
            ),
        )
        assertEquals(
            "Teléfono: sin nodo (0)",
            nodeDiagnosticLabel(
                WearTransportStatus(
                    playServicesOk = true,
                    playServicesLabel = "GMS: OK",
                    connectedNodeCount = 0,
                ),
            ),
        )
        assertEquals(
            "Teléfono: buscando nodo…",
            nodeDiagnosticLabel(WearTransportStatus(playServicesOk = true, playServicesLabel = "GMS: OK")),
        )
    }

    @Test
    fun jsonRawTextOrNullKeepsSdpExactAndRejectsJsonNull() {
        val sdp = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        assertEquals(sdp, jsonRawTextOrNull(JSONObject().put("sdp", sdp), "sdp"))
        assertNull(jsonRawTextOrNull(JSONObject().put("sdp", JSONObject.NULL), "sdp"))
        assertNull(jsonRawTextOrNull(JSONObject(), "sdp"))
        assertNull(jsonRawTextOrNull(null, "sdp"))
    }

    @Test
    fun isUsableSdpValidatesPrefixAndMediaLine() {
        assertTrue(isUsableSdp("v=0\r\ns=-\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"))
        assertTrue(isUsableSdp("v=0\nm=video 9 UDP/TLS/RTP/SAVPF 96\n"))
        assertFalse(isUsableSdp(null))
        assertFalse(isUsableSdp(""))
        assertFalse(isUsableSdp("null"))
        assertFalse(isUsableSdp("v=0\r\ns=-\r\n"))
        assertFalse(isUsableSdp(" m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"))
    }

    @Test
    fun formatReceivedSummaryCountsCandidatesAndCompactsErrors() {
        assertEquals("Recibido: —", formatReceivedSummary(emptyMap()))
        assertEquals(
            "Recibido: config offer cand×2",
            formatReceivedSummary(linkedMapOf("config" to 1, "offer" to 1, "candidate" to 2)),
        )
        assertEquals("Recibido: phone.idle×3", formatReceivedSummary(mapOf("phone.idle" to 3)))
        assertEquals("abc def", shortDiagnosticError("  abc\n def  "))
    }
}
