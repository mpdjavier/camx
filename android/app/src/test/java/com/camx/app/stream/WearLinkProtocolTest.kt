package com.camx.app.stream

import com.camx.app.CamXState
import com.camx.app.RecordingPhase
import com.camx.app.SessionPhase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearLinkProtocolTest {

    @Test
    fun buildControlStateJsonIncludesRecordingZoomAndPhoto() {
        val state = CamXState(
            session = SessionPhase.ACTIVE,
            recording = RecordingPhase.RECORDING,
            recordingDurationMs = 12_500L,
            recordingFile = "/tmp/CamX_a.mp4",
            lastPhotoFile = "/tmp/CamX_foto.jpg",
            zoomRatio = 3f,
            minZoomRatio = 1f,
            maxZoomRatio = 5f,
        )
        val json = JSONObject(buildControlStateJson(state))
        assertEquals("recording.state", json.getString("type"))
        assertTrue(json.getBoolean("cameraActive"))
        assertEquals("recording", json.getString("state"))
        assertEquals(12_500L, json.getLong("durationMs"))
        assertEquals("/tmp/CamX_a.mp4", json.getString("file"))
        assertEquals(3.0, json.getJSONObject("zoom").getDouble("ratio"), 0.001)
        assertEquals(1.0, json.getJSONObject("zoom").getDouble("min"), 0.001)
        assertEquals(5.0, json.getJSONObject("zoom").getDouble("max"), 0.001)
        assertEquals("/tmp/CamX_foto.jpg", json.getJSONObject("photo").getString("file"))
        assertFalse(json.has("unexpected"))
    }

    @Test
    fun buildControlStateJsonFallsBackToLastFilesAndNullErrors() {
        val idle = CamXState()
        val json = JSONObject(buildControlStateJson(idle))
        assertFalse(json.getBoolean("cameraActive"))
        assertEquals("idle", json.getString("state"))
        assertTrue(json.isNull("file"))
        assertTrue(json.isNull("error"))
        assertTrue(json.getJSONObject("photo").isNull("file"))
        assertTrue(json.getJSONObject("photo").isNull("error"))

        val withLast = CamXState(
            session = SessionPhase.STARTING,
            recording = RecordingPhase.PAUSED,
            lastRecordingFile = "/tmp/CamX_old.mp4",
            recordingError = "err",
        )
        val second = JSONObject(buildControlStateJson(withLast))
        assertEquals("/tmp/CamX_old.mp4", second.getString("file"))
        assertEquals("err", second.getString("error"))
        assertEquals("paused", second.getString("state"))
        assertFalse(second.getBoolean("cameraActive"))
    }

    @Test
    fun processControlMessageRoutesCommands() {
        val commands = mutableListOf<ControlCommand>()
        var stateRequests = 0
        var zoom: Float? = null
        var photos = 0
        val errors = mutableListOf<Pair<String, String>>()
        fun handle(text: String, commandError: String? = null, zoomError: String? = null, photoError: String? = null) {
            processControlMessage(
                text = text,
                onStateRequest = { stateRequests++ },
                onSetZoom = {
                    zoom = it
                    zoomError
                },
                onTakePhoto = {
                    photos++
                    photoError
                },
                onCommand = {
                    commands.add(it)
                    commandError
                },
                sendError = { command, message -> errors.add(command to message) },
            )
        }

        handle("""{"type":"state.request"}""")
        handle("""{"type":"record.start"}""")
        handle("""{"type":"record.pause"}""")
        handle("""{"type":"record.resume"}""")
        handle("""{"type":"record.stop"}""")
        handle("""{"type":"camera.zoom","ratio":2.5}""")
        handle("""{"type":"camera.photo"}""")
        handle("not json")
        handle("""{"type":"state.request"}""", commandError = "x", zoomError = "y", photoError = "z")

        assertEquals(2, stateRequests)
        assertEquals(
            listOf(
                ControlCommand.RECORD_START,
                ControlCommand.RECORD_PAUSE,
                ControlCommand.RECORD_RESUME,
                ControlCommand.RECORD_STOP,
            ),
            commands,
        )
        assertEquals(2.5f, zoom!!, 0.001f)
        assertEquals(1, photos)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun processControlMessageReportsErrorsFromHandlers() {
        val errors = mutableListOf<Pair<String, String>>()
        fun handle(text: String, commandError: String? = null, zoomError: String? = null, photoError: String? = null) {
            processControlMessage(
                text = text,
                onStateRequest = {},
                onSetZoom = { zoomError },
                onTakePhoto = { photoError },
                onCommand = { commandError },
                sendError = { command, message -> errors.add(command to message) },
            )
        }

        handle("""{"type":"camera.zoom","ratio":"abc"}""")
        handle("""{"type":"camera.zoom"}""")
        handle("""{"type":"camera.zoom","ratio":1.5}""", zoomError = "zoom fail")
        handle("""{"type":"camera.photo"}""", photoError = "photo fail")
        handle("""{"type":"record.start"}""", commandError = "record fail")
        handle("""{"type":"record.bogus"}""")

        assertEquals(
            listOf(
                "camera.zoom" to "Nivel de zoom inválido.",
                "camera.zoom" to "Nivel de zoom inválido.",
                "camera.zoom" to "zoom fail",
                "camera.photo" to "photo fail",
                "record.start" to "record fail",
                "record.bogus" to "Comando desconocido.",
            ),
            errors,
        )
    }

    @Test
    fun phoneWearLinkMessageHelpersEncodeSessionOnlyWhenPresent() {
        assertNull(WearLinkManager.idleMessage("  ").opt("session"))
        assertEquals("s1", WearLinkManager.idleMessage("s1").getString("session"))
        assertEquals("phone.idle", WearLinkManager.idleMessage(null).getString("type"))

        val error = WearLinkManager.errorMessage("", "falló")
        assertEquals("error", error.getString("type"))
        assertEquals("falló", error.getString("message"))
        assertFalse(error.has("session"))
        assertEquals("s2", WearLinkManager.errorMessage("s2", "x").getString("session"))

        val replaced = WearLinkManager.replacedMessage("s3")
        assertEquals("replaced", replaced.getString("type"))
        assertEquals("s3", replaced.getString("session"))
        assertFalse(WearLinkManager.replacedMessage(null).has("session"))
    }

    @Test
    fun normalizeRemoteSdpRepairsTrailingNewlineLostByTrim() {
        val valid = "v=0\r\n" +
            "o=- 1 2 IN IP4 127.0.0.1\r\n" +
            "s=-\r\n" +
            "t=0 0\r\n" +
            "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n" +
            "c=IN IP4 0.0.0.0\r\n" +
            "a=mid:0\r\n" +
            "a=max-message-size:262144\r\n"
        assertEquals(valid, normalizeRemoteSdpForWebRtc(valid))
        // Regresión del fallo "SessionDescription is NULL.": el teléfono
        // recortaba el SDP del reloj con .trim() y perdía el salto final.
        assertEquals(valid, normalizeRemoteSdpForWebRtc(valid.trim()))
        assertEquals(valid, normalizeRemoteSdpForWebRtc(valid.removeSuffix("\r\n")))
        val lfOnly = valid.replace("\r\n", "\n")
        assertEquals(lfOnly, normalizeRemoteSdpForWebRtc(lfOnly))
        assertEquals(lfOnly, normalizeRemoteSdpForWebRtc(lfOnly.trim()))
        assertNull(normalizeRemoteSdpForWebRtc(""))
        assertNull(normalizeRemoteSdpForWebRtc("   "))
        assertNull(normalizeRemoteSdpForWebRtc("null"))
        assertNull(normalizeRemoteSdpForWebRtc("v=0\r\ns=-\r\n"))
        assertNull(normalizeRemoteSdpForWebRtc("m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"))
    }

    @Test
    fun jsonSdpOrNullKeepsSdpExactAndRejectsJsonNull() {
        val sdp = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        val json = JSONObject().put("type", "answer").put("sdp", sdp)
        assertEquals(sdp, jsonSdpOrNull(json))
        assertNull(jsonSdpOrNull(JSONObject().put("sdp", JSONObject.NULL)))
        assertNull(jsonSdpOrNull(JSONObject()))
        assertNull(jsonSdpOrNull(JSONObject().put("sdp", "  ")))
    }

    @Test
    fun phoneWearLinkDefaultsAdvertiseStunServers() {
        val array = WearLinkManager.defaultIceServersJson()
        assertEquals(WearLinkManager.DEFAULT_STUN_URLS.size, array.length())
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            assertEquals(WearLinkManager.DEFAULT_STUN_URLS[i], item.getJSONArray("urls").getString(0))
            assertFalse(item.has("credential"))
        }
        assertTrue(WearLinkManager.DEFAULT_STUN_URLS.all { it.startsWith("stun:") })
    }
}
