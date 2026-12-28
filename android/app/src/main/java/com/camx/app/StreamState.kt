package com.camx.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class SessionPhase { IDLE, STARTING, ACTIVE, ERROR }

enum class RecordingPhase { IDLE, STARTING, RECORDING, PAUSED, STOPPING, ERROR }

enum class SignalingPhase {
    DISABLED,
    CONNECTING,
    WAITING_FOR_VIEWER,
    NEGOTIATING,
    STREAMING,
    RECONNECTING,
}

data class CamXState(
    val session: SessionPhase = SessionPhase.IDLE,
    val cameraActive: Boolean = false,
    val sessionError: String? = null,
    val recording: RecordingPhase = RecordingPhase.IDLE,
    val recordingDurationMs: Long = 0L,
    val recordingFile: String? = null,
    val lastRecordingFile: String? = null,
    val recordingError: String? = null,
    val photoInProgress: Boolean = false,
    val lastPhotoFile: String? = null,
    val photoError: String? = null,
    val zoomRatio: Float = 1f,
    val minZoomRatio: Float = 1f,
    val maxZoomRatio: Float = 1f,
    val signaling: SignalingPhase = SignalingPhase.DISABLED,
    val signalingMessage: String? = null,
    val dataChannelOpen: Boolean = false,
    val appliedHost: String = "",
    val appliedPort: Int = 8080,
    val diagnostics: ConnectionDiagnostics = ConnectionDiagnostics(),
) {
    val isSessionRunning: Boolean
        get() = session == SessionPhase.ACTIVE || session == SessionPhase.STARTING

    val canStartRecording: Boolean
        get() = session == SessionPhase.ACTIVE &&
            (recording == RecordingPhase.IDLE || recording == RecordingPhase.ERROR)

    val hasZoom: Boolean
        get() = maxZoomRatio - minZoomRatio > 0.02f
}

class StreamStateStore {
    private val _state = MutableStateFlow(CamXState())
    val state: StateFlow<CamXState> = _state.asStateFlow()

    fun update(transform: (CamXState) -> CamXState) {
        _state.update(transform)
    }

    fun resetForIdle(keepLastRecording: Boolean = true) {
        _state.update { current ->
            CamXState(
                lastRecordingFile = if (keepLastRecording) current.lastRecordingFile else null,
                lastPhotoFile = if (keepLastRecording) current.lastPhotoFile else null,
            )
        }
    }
}
