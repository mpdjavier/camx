package com.camx.app.stream

import com.camx.app.CamXState
import com.camx.app.RecordingPhase
import com.camx.app.SessionPhase
import org.json.JSONObject

enum class ControlCommand {
    RECORD_START,
    RECORD_PAUSE,
    RECORD_RESUME,
    RECORD_STOP,
}

/**
 * Construye el JSON `recording.state` que el teléfono envía por el DataChannel
 * "control" a cada visor conectado (PC o reloj).
 */
fun buildControlStateJson(state: CamXState): String {
    val recordingState = when (state.recording) {
        RecordingPhase.IDLE -> "idle"
        RecordingPhase.STARTING -> "starting"
        RecordingPhase.RECORDING -> "recording"
        RecordingPhase.PAUSED -> "paused"
        RecordingPhase.STOPPING -> "stopping"
        RecordingPhase.ERROR -> "error"
    }
    val zoomPayload = JSONObject()
        .put("ratio", state.zoomRatio.toDouble())
        .put("min", state.minZoomRatio.toDouble())
        .put("max", state.maxZoomRatio.toDouble())
    val photoPayload = JSONObject()
        .put("inProgress", state.photoInProgress)
        .put("file", state.lastPhotoFile ?: JSONObject.NULL)
        .put("error", state.photoError ?: JSONObject.NULL)
    val payload = JSONObject()
        .put("type", "recording.state")
        .put("cameraActive", state.session == SessionPhase.ACTIVE)
        .put("state", recordingState)
        .put("durationMs", state.recordingDurationMs)
        .put("file", state.recordingFile ?: state.lastRecordingFile ?: JSONObject.NULL)
        .put("error", state.recordingError ?: JSONObject.NULL)
        .put("zoom", zoomPayload)
        .put("photo", photoPayload)
    return payload.toString()
}

/**
 * Procesa un mensaje recibido por el DataChannel "control" de cualquier visor.
 * Los rechazos se devuelven al visor con `command.error` mediante [sendError].
 */
internal fun processControlMessage(
    text: String,
    onStateRequest: () -> Unit,
    onSetZoom: (Float) -> String?,
    onTakePhoto: () -> String?,
    onCommand: (ControlCommand) -> String?,
    sendError: (command: String, message: String) -> Unit,
) {
    val json = try {
        JSONObject(text)
    } catch (_: Throwable) {
        return
    }
    val commandName = json.optString("type")
    if (commandName == "state.request") {
        onStateRequest()
        return
    }
    if (commandName == "camera.zoom") {
        val ratio = json.optDouble("ratio", Double.NaN)
        if (ratio.isNaN() || !ratio.isFinite()) {
            sendError(commandName, "Nivel de zoom inválido.")
            return
        }
        val error = onSetZoom(ratio.toFloat())
        if (error != null) {
            sendError(commandName, error)
        }
        return
    }
    if (commandName == "camera.photo") {
        val error = onTakePhoto()
        if (error != null) {
            sendError(commandName, error)
        }
        return
    }
    val command = when (commandName) {
        "record.start" -> ControlCommand.RECORD_START
        "record.pause" -> ControlCommand.RECORD_PAUSE
        "record.resume" -> ControlCommand.RECORD_RESUME
        "record.stop" -> ControlCommand.RECORD_STOP
        else -> {
            sendError(commandName, "Comando desconocido.")
            return
        }
    }
    val error = onCommand(command)
    if (error != null) {
        sendError(commandName, error)
    }
}
