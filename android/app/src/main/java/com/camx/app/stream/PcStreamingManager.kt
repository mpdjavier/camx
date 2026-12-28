package com.camx.app.stream

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.camx.app.ConnectionDiagnostics
import com.camx.app.PcSettings
import com.camx.app.SignalingPhase
import com.camx.app.StreamStateStore
import com.camx.app.candidateTypeFromSdp
import com.camx.app.describeIceCandidate
import com.camx.app.describeSignalingDisconnect
import com.camx.app.resetPeerInfo
import com.camx.app.withLocalCandidate
import com.camx.app.withRemoteCandidate
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame

/**
 * Coordina la parte "PC": señalización WebSocket, sesión WebRTC con el visor y
 * canal de control para grabar. Si la PC desaparece, esta capa se queda en
 * RECONNECTING y el resto de CamX (cámara + grabación local) sigue funcionando.
 */
class PcStreamingManager(
    context: Context,
    private val stateStore: StreamStateStore,
    private val onFrameConsumerChanged: (((VideoFrame) -> Unit)?) -> Unit,
    private val onCommand: (ControlCommand) -> String?,
    private val onTakePhoto: () -> String?,
    private val onSetZoom: (Float) -> String?,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var engine: WebRtcEngine? = null
    private var currentSettings: PcSettings? = null
    private var currentIceServers: List<PeerConnection.IceServer> = emptyList()
    private var stopped = false

    private val signaling = SignalingClient(
        onOpen = {
            if (!stopped) {
                setSignaling(SignalingPhase.WAITING_FOR_VIEWER, "PC conectada; esperando visor…")
                stateStore.update {
                    it.copy(
                        diagnostics = it.diagnostics.copy(
                            signalingOpen = true,
                            lastFailure = null,
                            retryAttempt = 0,
                            retryInMs = null,
                            lastConnectedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        },
        onMessage = { message ->
            if (!stopped) handleSignalingMessage(message)
        },
        onDisconnected = { reason ->
            if (!stopped) {
                closePeerSession()
                Log.d(TAG, "Señalización caída: $reason")
                setSignaling(SignalingPhase.RECONNECTING, describeSignalingDisconnect(reason))
                stateStore.update {
                    it.copy(
                        diagnostics = it.diagnostics.copy(
                            signalingOpen = false,
                            lastFailure = reason,
                        ),
                    )
                }
            }
        },
        onConnecting = { endpoint, attempt ->
            if (!stopped) {
                stateStore.update {
                    it.copy(
                        diagnostics = it.diagnostics.copy(
                            endpoint = endpoint,
                            attempts = attempt,
                            signalingOpen = false,
                            lastAttemptAtMs = System.currentTimeMillis(),
                            retryAttempt = 0,
                            retryInMs = null,
                        ),
                    )
                }
            }
        },
        onReconnectScheduled = { attempt, delayMs ->
            if (!stopped) {
                stateStore.update {
                    it.copy(
                        diagnostics = it.diagnostics.copy(
                            retryAttempt = attempt,
                            retryInMs = delayMs,
                        ),
                    )
                }
            }
        },
    )

    private val engineListener = object : WebRtcEngine.Listener {
        override fun onLocalDescription(description: SessionDescription) {
            if (stopped) return
            val sent = signaling.sendSignal(
                JSONObject()
                    .put("type", "offer")
                    .put("sdp", description.description),
            )
            if (sent) {
                setSignaling(SignalingPhase.NEGOTIATING, "Oferta enviada; esperando respuesta de la PC…")
            }
        }

        override fun onLocalIceCandidate(candidate: IceCandidate) {
            if (stopped) return
            val candidateType = candidateTypeFromSdp(candidate.sdp)
            stateStore.update {
                it.copy(diagnostics = it.diagnostics.withLocalCandidate(candidateType))
            }
            val data = JSONObject()
                .put("type", "candidate")
                .put("candidate", candidate.sdp)
                .put("sdpMLineIndex", candidate.sdpMLineIndex)
            candidate.sdpMid?.let { data.put("sdpMid", it) }
            signaling.sendSignal(data)
        }

        override fun onConnectionState(state: PeerConnection.PeerConnectionState) {
            if (stopped) return
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    setSignaling(SignalingPhase.STREAMING, "Transmitiendo a la PC")
                    updateDiag { it.copy(peerConnectionState = "connected") }
                }

                PeerConnection.PeerConnectionState.NEW,
                PeerConnection.PeerConnectionState.CONNECTING,
                -> {
                    setSignaling(SignalingPhase.NEGOTIATING, "Conectando con la PC…")
                    updateDiag { it.copy(peerConnectionState = state.name.lowercase()) }
                }

                PeerConnection.PeerConnectionState.DISCONNECTED -> {
                    setSignaling(SignalingPhase.NEGOTIATING, "Conexión inestable con la PC…")
                    updateDiag { it.copy(peerConnectionState = "disconnected") }
                }

                PeerConnection.PeerConnectionState.FAILED -> {
                    closePeerSession()
                    signaling.requestViewer()
                    setSignaling(SignalingPhase.NEGOTIATING, "Reintentando conexión con el visor…")
                    updateDiag { it.copy(peerConnectionState = "failed") }
                }

                PeerConnection.PeerConnectionState.CLOSED -> {
                    updateDiag { it.copy(peerConnectionState = "closed") }
                }
            }
        }

        override fun onDataChannelState(state: DataChannel.State) {
            if (stopped) return
            stateStore.update {
                it.copy(
                    dataChannelOpen = state == DataChannel.State.OPEN,
                    diagnostics = it.diagnostics.copy(dataChannelState = state.name.lowercase()),
                )
            }
            if (state == DataChannel.State.OPEN) {
                pushState()
            }
        }

        override fun onControlMessage(text: String) {
            if (!stopped) handleControlMessage(text)
        }

        override fun onEngineError(message: String) {
            if (stopped) return
            stateStore.update {
                it.copy(
                    signalingMessage = "Error de transmisión: $message",
                    diagnostics = it.diagnostics.copy(lastEngineError = message),
                )
            }
        }

        override fun onIceConnectionState(state: PeerConnection.IceConnectionState) {
            if (stopped) return
            updateDiag { it.copy(iceConnectionState = state.name.lowercase()) }
        }

        override fun onIceGatheringState(state: PeerConnection.IceGatheringState) {
            if (stopped) return
            updateDiag { it.copy(iceGatheringState = state.name.lowercase()) }
        }

        override fun onIceCandidateError(
            address: String,
            port: Int,
            url: String,
            errorCode: Int,
            errorText: String,
        ) {
            if (stopped) return
            updateDiag {
                it.copy(
                    iceErrors = it.iceErrors + 1,
                    lastIceError = buildString {
                        if (url.isNotBlank()) append(url) else append("$address:$port")
                        append(" — ")
                        append(errorText.ifBlank { "error ICE $errorCode" })
                        append(" (código $errorCode)")
                    },
                )
            }
        }

        override fun onSelectedCandidatePair(localSdp: String?, remoteSdp: String?, reason: String) {
            if (stopped) return
            val summary = "local ${describeIceCandidate(localSdp)} ↔ remoto ${describeIceCandidate(remoteSdp)}" +
                if (reason.isNotBlank()) " ($reason)" else ""
            updateDiag { it.copy(selectedPair = summary) }
        }
    }

    fun start(initialSettings: PcSettings) {
        if (stopped) return
        applySettings(initialSettings)
    }

    fun updateSettings(newSettings: PcSettings) {
        if (stopped || newSettings == currentSettings) return
        applySettings(newSettings)
    }

    fun pushState() {
        if (stopped) return
        val eng = engine ?: return
        eng.sendControlMessage(buildControlStateJson(stateStore.state.value))
    }

    fun stop() {
        if (stopped) return
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        signaling.disconnect()
        closePeerSession()
        disposeEngine()
    }

    private fun applySettings(newSettings: PcSettings) {
        currentSettings = newSettings
        signaling.disconnect()
        closePeerSession()

        if (!newSettings.isConfigured) {
            disposeEngine()
            stateStore.update {
                it.copy(
                    appliedHost = "",
                    appliedPort = newSettings.port,
                    signaling = SignalingPhase.DISABLED,
                    signalingMessage = "PC no configurada; solo grabación local.",
                    dataChannelOpen = false,
                    diagnostics = ConnectionDiagnostics(),
                )
            }
            return
        }

        val displayEndpoint = newSettings.signalingDisplayUrl()
        try {
            ensureEngine()
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo inicializar WebRTC", t)
            disposeEngine()
            stateStore.update {
                it.copy(
                    appliedHost = newSettings.host,
                    appliedPort = newSettings.port,
                    signaling = SignalingPhase.DISABLED,
                    signalingMessage = "No se pudo iniciar WebRTC; la grabación local sigue disponible.",
                    dataChannelOpen = false,
                    diagnostics = ConnectionDiagnostics(
                        endpoint = displayEndpoint,
                        lastEngineError = "No se pudo inicializar WebRTC: ${t.message ?: "error"}",
                    ),
                )
            }
            return
        }

        stateStore.update {
            it.copy(
                appliedHost = newSettings.host,
                appliedPort = newSettings.port,
                signaling = SignalingPhase.CONNECTING,
                signalingMessage = "Conectando a ${newSettings.displayEndpoint}…",
                dataChannelOpen = false,
                diagnostics = ConnectionDiagnostics(endpoint = displayEndpoint),
            )
        }
        signaling.connect(newSettings)
    }

    private fun handleSignalingMessage(message: JSONObject) {
        when (message.optString("type")) {
            "config" -> {
                val parsed = parseIceServers(message.optJSONArray("iceServers"))
                currentIceServers = parsed
                engine?.setIceServers(parsed)
                Log.d(TAG, "Configuración ICE recibida: ${parsed.size} servidor(es)")
            }

            "viewer-ready" -> onViewerReady()

            "viewer-left" -> {
                closePeerSession()
                setSignaling(SignalingPhase.WAITING_FOR_VIEWER, "Visor desconectado; esperando visor…")
            }

            "signal" -> {
                val data = message.optJSONObject("data") ?: return
                when (data.optString("type")) {
                    "answer" -> {
                        val sdp = data.optString("sdp", "")
                        if (sdp.isNotBlank()) engine?.handleRemoteAnswer(sdp)
                    }

                    "candidate" -> {
                        val candidate = data.optString("candidate", "")
                        if (candidate.isBlank()) return
                        val sdpMid = if (data.has("sdpMid") && !data.isNull("sdpMid")) {
                            data.optString("sdpMid")
                        } else {
                            null
                        }
                        val mLineIndex = data.optInt("sdpMLineIndex", 0)
                        updateDiag { it.withRemoteCandidate(candidateTypeFromSdp(candidate)) }
                        engine?.addRemoteIceCandidate(IceCandidate(sdpMid, mLineIndex, candidate))
                    }
                }
            }
        }
    }

    private fun onViewerReady() {
        closePeerSession()
        val eng = try {
            ensureEngine()
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo inicializar WebRTC para el visor", t)
            updateDiag { it.copy(lastEngineError = "No se pudo inicializar WebRTC para el visor: ${t.message ?: "error"}") }
            setSignaling(SignalingPhase.RECONNECTING, "No se pudo iniciar WebRTC; reintentando…")
            return
        }
        updateDiag { it.resetPeerInfo().copy(peerConnectionState = "new") }
        setSignaling(SignalingPhase.NEGOTIATING, "Visor conectado; negociando…")
        onFrameConsumerChanged { frame -> eng.pushFrame(frame) }
        try {
            eng.createOfferSession()
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo crear la oferta WebRTC", t)
            onFrameConsumerChanged(null)
            closePeerSession()
            updateDiag { it.copy(lastEngineError = "No se pudo crear la oferta WebRTC: ${t.message ?: "error"}") }
            setSignaling(SignalingPhase.NEGOTIATING, "No se pudo iniciar la transmisión; esperando visor…")
        }
    }

    private fun handleControlMessage(text: String) {
        processControlMessage(
            text = text,
            onStateRequest = { pushState() },
            onSetZoom = onSetZoom,
            onTakePhoto = onTakePhoto,
            onCommand = onCommand,
            sendError = { command, message -> sendCommandError(command, message) },
        )
    }

    private fun sendCommandError(command: String, message: String) {
        val payload = JSONObject()
            .put("type", "command.error")
            .put("command", command)
            .put("message", message)
        engine?.sendControlMessage(payload.toString())
    }

    private fun closePeerSession() {
        onFrameConsumerChanged(null)
        stateStore.update {
            it.copy(
                dataChannelOpen = false,
                diagnostics = it.diagnostics.resetPeerInfo(),
            )
        }
        engine?.closeSession()
    }

    private fun ensureEngine(): WebRtcEngine {
        engine?.let { return it }
        val created = WebRtcEngine(appContext)
        created.listener = engineListener
        if (currentIceServers.isNotEmpty()) {
            created.setIceServers(currentIceServers)
        }
        engine = created
        return created
    }

    private fun parseIceServers(array: JSONArray?): List<PeerConnection.IceServer> {
        if (array == null) return emptyList()
        val result = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val urls = mutableListOf<String>()
            val urlsField = item.opt("urls")
            when (urlsField) {
                is String -> if (urlsField.isNotBlank()) urls.add(urlsField.trim())
                is JSONArray -> {
                    for (j in 0 until urlsField.length()) {
                        val u = urlsField.optString(j, "").trim()
                        if (u.isNotBlank()) urls.add(u)
                    }
                }
            }
            if (urls.isEmpty()) continue
            val builder = PeerConnection.IceServer.builder(urls)
            val user = item.optString("username", "").trim()
            val cred = item.optString("credential", "").trim()
            if (user.isNotEmpty()) builder.setUsername(user)
            if (cred.isNotEmpty()) builder.setPassword(cred)
            result.add(builder.createIceServer())
        }
        return result
    }

    private fun disposeEngine() {
        val eng = engine
        engine = null
        if (eng != null) {
            eng.listener = null
            eng.dispose()
        }
    }

    private fun updateDiag(transform: (ConnectionDiagnostics) -> ConnectionDiagnostics) {
        stateStore.update { it.copy(diagnostics = transform(it.diagnostics)) }
    }

    private fun setSignaling(phase: SignalingPhase, message: String) {
        stateStore.update {
            it.copy(
                signaling = phase,
                signalingMessage = message,
                dataChannelOpen = if (phase == SignalingPhase.NEGOTIATING || phase == SignalingPhase.STREAMING) {
                    it.dataChannelOpen
                } else {
                    false
                },
            )
        }
    }

    private companion object {
        const val TAG = "CamXPcStream"
    }
}
