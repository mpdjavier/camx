package com.camx.wear

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearProtocolTest {

    @Test
    fun parseRecordingStateWithZoomAndPhoto() {
        val raw = """
            {
              "type": "recording.state",
              "cameraActive": true,
              "state": "recording",
              "durationMs": 12500,
              "file": "/storage/emulated/0/Android/data/com.camx.app/files/Movies/CamX/CamX_a.mp4",
              "error": null,
              "zoom": { "ratio": 3.0, "min": 1.0, "max": 5.0 },
              "photo": {
                "inProgress": false,
                "file": "/storage/emulated/0/Android/data/com.camx.app/files/Movies/CamX/CamX_foto.jpg",
                "error": null
              }
            }
        """.trimIndent()
        val control = parseControlStateMessage(JSONObject(raw), nowElapsedMs = 1_000L)

        assertTrue(control.cameraActive)
        assertEquals("recording", control.recordingState)
        assertEquals(12_500L, control.durationMs)
        assertEquals("CamX_a.mp4", photoFileName(control.recordingFile!!))
        assertNull(control.recordingError)
        assertEquals(3.0f, control.zoomRatio, 0.0001f)
        assertEquals(1.0f, control.zoomMin, 0.0001f)
        assertEquals(5.0f, control.zoomMax, 0.0001f)
        assertFalse(control.photoInProgress)
        assertEquals("CamX_foto.jpg", photoFileName(control.lastPhotoFile!!))
        assertNull(control.photoError)
        assertEquals(1_000L, control.updatedAtMs)
        assertTrue(control.canPause)
        assertFalse(control.canResume)
        assertTrue(control.canStop)
        assertFalse(control.canStart)
        assertTrue(control.canTakePhoto)
        assertTrue(control.canZoom)
    }

    @Test
    fun parseClampsZoomAndHandlesNullFields() {
        val raw = """
            {
              "type": "recording.state",
              "cameraActive": true,
              "state": "idle",
              "durationMs": -5,
              "file": null,
              "error": null,
              "zoom": { "ratio": 9.0, "min": 1.0, "max": 4.0 },
              "photo": { "inProgress": true, "file": null, "error": "No se pudo tomar la foto" }
            }
        """.trimIndent()
        val control = parseControlStateMessage(JSONObject(raw), nowElapsedMs = 50L)

        assertEquals(4.0f, control.zoomRatio, 0.0001f)
        assertEquals(0L, control.durationMs)
        assertNull(control.recordingFile)
        assertNull(control.recordingError)
        assertTrue(control.photoInProgress)
        assertNull(control.lastPhotoFile)
        assertEquals("No se pudo tomar la foto", control.photoError)
        assertFalse(control.canTakePhoto)
        assertTrue(control.canStart)
        assertFalse(control.canPause)
        assertFalse(control.canStop)
    }

    @Test
    fun parseUnknownStateBecomesError() {
        val raw = """{"type":"recording.state","cameraActive":true,"state":"grabando","error":"Fallo de prueba"}"""
        val control = parseControlStateMessage(JSONObject(raw), nowElapsedMs = 10L)

        assertEquals("error", control.recordingState)
        assertEquals("Fallo de prueba", control.recordingError)
        assertFalse(control.canPause)
        assertFalse(control.canResume)
        assertFalse(control.canStop)
        assertTrue(control.canStart)
        assertEquals(1.0f, control.zoomRatio, 0.0001f)
        assertEquals(1.0f, control.zoomMin, 0.0001f)
        assertEquals(1.0f, control.zoomMax, 0.0001f)
        assertFalse(control.canZoom)
        assertFalse(control.photoInProgress)
        assertTrue(control.canTakePhoto)
    }

    @Test
    fun cameraInactiveDisablesAllControls() {
        val raw = """{"type":"recording.state","cameraActive":false,"state":"idle","zoom":{"ratio":2.0,"min":1.0,"max":4.0}}"""
        val control = parseControlStateMessage(JSONObject(raw), nowElapsedMs = 10L)

        assertFalse(control.canStart)
        assertFalse(control.canPause)
        assertFalse(control.canResume)
        assertFalse(control.canStop)
        assertFalse(control.canTakePhoto)
        assertFalse(control.canZoom)
        assertEquals(2.0f, control.zoomRatio, 0.0001f)
    }

    @Test
    fun liveDurationExtrapolatesOnlyWhileRecording() {
        val recording = WearControlState(
            cameraActive = true,
            recordingState = "recording",
            durationMs = 10_000L,
            updatedAtMs = 5_000L,
        )
        assertEquals(10_000L, wearLiveDurationMs(recording, 4_000L))
        assertEquals(11_500L, wearLiveDurationMs(recording, 6_500L))

        val paused = recording.copy(recordingState = "paused")
        assertEquals(10_000L, wearLiveDurationMs(paused, 60_000L))

        val idle = recording.copy(recordingState = "idle")
        assertEquals(10_000L, wearLiveDurationMs(idle, 60_000L))

        val noStamp = recording.copy(updatedAtMs = 0L)
        assertEquals(10_000L, wearLiveDurationMs(noStamp, 60_000L))
    }

    @Test
    fun durationAndZoomFormatting() {
        assertEquals("00:00", formatWearDuration(0L))
        assertEquals("00:00", formatWearDuration(-2_000L))
        assertEquals("00:59", formatWearDuration(59_999L))
        assertEquals("01:00", formatWearDuration(60_000L))
        assertEquals("59:59", formatWearDuration(3_599_000L))
        assertEquals("01:00:00", formatWearDuration(3_600_000L))
        assertEquals("01:02:03", formatWearDuration(3_723_000L))

        assertEquals("1.0x", formatWearZoom(1.0f))
        assertEquals("2.5x", formatWearZoom(2.46f))
        assertEquals("1.0x", formatWearZoom(Float.NaN))
    }

    @Test
    fun photoFileNameHandlesBothSeparators() {
        assertEquals("CamX_1.jpg", photoFileName("/storage/emulated/0/Movies/CamX/CamX_1.jpg"))
        assertEquals("CamX_2.jpg", photoFileName("""C:\Users\CamX\CamX_2.jpg"""))
        assertEquals("CamX_3.jpg", photoFileName("CamX_3.jpg"))
        assertEquals("1.jpg", photoFileName("Carpeta/CamX/1.jpg"))
    }
}
