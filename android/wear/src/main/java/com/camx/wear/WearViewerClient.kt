package com.camx.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.abs

/**
 * Visor CamX para Wear OS con enlace directo al teléfono.
 *
 * La señalización viaja por Wear Data Layer (`WearLinkTransport`, mensajes en
 * `/camx/wear/link`): el reloj envía `viewer.hello` y el teléfono responde
 * `config` + oferta WebRTC, `candidate` y `answer` de vuelta. El video llega
 * P2P por WebRTC (sin PC de por medio) y el DataChannel "control" envía
 * comandos (grabar/pausar/reanudar/detener, foto, zoom) y recibe
 * `recording.state`.
 *
 * Si el teléfono no tiene la cámara activa responde `phone.idle`; el reloj
 * queda a la espera y reintenta con una sesión nueva. Si otro reloj toma el
 * enlace, el teléfono envía `replaced` y aquí se pasa a REPLACED sin reintentar
 * hasta que el usuario pulse Reconectar.
 */
class WearViewerClient(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val transport = WearLinkTransport(appContext)

    private val _state = MutableStateFlow(WearViewerState())
    val state: StateFlow<WearViewerState> = _state.asStateFlow()

    private val eglBase: EglBase = EglBase.create()
    val eglContext: EglBase.Context
        get() = eglBase.eglBaseContext
    private val factory: PeerConnectionFactory

    private var iceServers: List<PeerConnection.IceServer> = DEFAULT_STUN_URLS.map { url ->
        PeerConnection.IceServer.builder(listOf(url)).createIceServer()
    }

    private var generation = 0
    private var sessionId: String? = null
    private var helloSent = false
    private var retryAttempt = 0
    private var timerRunnable: Runnable? = null
    private var manualDisconnect = true
    private var disposed = false
    private val receivedCounts = LinkedHashMap<String, Int>()
    private var helloBlockedUntilMs = 0L
    private var protocolErrorLabel: String? = null

    private var peerConnection: PeerConnection? = null
    private var remoteDescriptionSet = false
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()
    private var videoTrack: VideoTrack? = null
    private var renderer: SurfaceViewRenderer? = null
    private var dataChannel: DataChannel? = null

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        factory = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()

        transport.listener = object : WearLinkTransport.Listener {
            override fun onMessage(payload: JSONObject) {
                runOnMain { handleTransportMessage(payload) }
            }

            override fun onPhoneAvailable() {
                runOnMain { handlePhoneAvailable() }
            }

            override fun onStatusChanged(status: WearTransportStatus) {
                runOnMain { handleTransportStatus(status) }
            }

            override fun onSendFailed(payload: JSONObject, error: String) {
                runOnMain { handleTransportSendFailed(payload, error) }
            }
        }
    }

    private fun updateDiagnostics(transform: (WearLinkDiagnostics) -> WearLinkDiagnostics) {
        _state.update { it.copy(diagnostics = transform(it.diagnostics)) }
    }

    private fun recordReceived(type: String) {
        val count = (receivedCounts[type] ?: 0) + 1
        receivedCounts[type] = count
        updateDiagnostics { it.copy(receivedLabel = formatReceivedSummary(receivedCounts)) }
    }

    private fun setProtocolError(message: String) {
        protocolErrorLabel = shortDiagnosticError(message)
        updateDiagnostics { it.copy(errorLabel = protocolErrorLabel) }
    }

    private fun clearProtocolError() {
        protocolErrorLabel = null
        updateDiagnostics { it.copy(errorLabel = null) }
    }

    private fun handleTransportStatus(status: WearTransportStatus) {
        if (disposed) return
        val nodeLabel = nodeDiagnosticLabel(status)
        updateDiagnostics {
            it.copy(
                playServicesOk = status.playServicesOk,
                playServicesLabel = status.playServicesLabel,
                nodeLabel = nodeLabel,
                errorLabel = status.lastError?.let { error -> shortDiagnosticError(error) } ?: protocolErrorLabel,
            )
        }
        if (!status.playServicesOk && !manualDisconnect) {
            val current = _state.value
            if (current.phase == WearConnectionPhase.CONNECTING && !helloSent) {
                _state.update {
                    it.copy(message = "Google Play Services no disponible en el reloj; Data Layer inactivo.")
                }
            }
        }
    }

    private fun handleTransportSendFailed(payload: JSONObject, error: String) {
        if (disposed || manualDisconnect) return
        val failedSession = payload.optString("session", "").trim()
        val current = sessionId
        if (failedSession.isNotEmpty() && failedSession != current) return
        val reason = shortDiagnosticError(error)
        when (payload.optString("type")) {
            "viewer.hello" -> {
                if (failedSession != current) return
                helloSent = false
                val waitMs = 1_500L
                helloBlockedUntilMs = SystemClock.elapsedRealtime() + waitMs
                protocolErrorLabel = reason
                updateDiagnostics {
                    it.copy(
                        helloLabel = "Saludo: falló",
                        errorLabel = reason,
                    )
                }
                val gen = generation
                cancelTimer()
                scheduleTimer(waitMs) {
                    if (disposed || manualDisconnect || gen != generation || sessionId != failedSession) {
                        return@scheduleTimer
                    }
                    startHandshakeNow(gen)
                }
            }

            "answer" -> {
                if (failedSession != current) return
                setProtocolError(reason)
                restartSoon(
                    generation,
                    WearConnectionPhase.NEGOTIATING,
                    "No se pudo responder al teléfono; reintentando…",
                    600L,
                )
            }

            else -> Unit
        }
    }

    // ---------------------------------------------------------------------
    // Conexión directa con el teléfono (Data Layer + WebRTC)
    // ---------------------------------------------------------------------

    /** Conecta automáticamente al abrir la app (idempotente si ya está conectado). */
    fun connect() {
        if (disposed) return
        val phase = _state.value.phase
        if (!manualDisconnect && phase != WearConnectionPhase.IDLE && phase != WearConnectionPhase.ERROR) {
            return
        }
        startFresh("Buscando el teléfono…")
    }

    fun disconnect() {
        if (disposed) return
        manualDisconnect = true
        generation++
        cancelTimer()
        sendCloseToPhone()
        closePeer()
        sessionId = null
        helloSent = false
        retryAttempt = 0
        transport.stop()
        _state.value = WearViewerState()
    }

    /**
     * Reinicia la sesión de video desde cero con un `viewer.hello` nuevo.
     * Se usa para "Reintentar"/"Reconectar" y tras errores de negociación.
     */
    fun requestNewSession() {
        if (disposed) return
        startFresh("Reiniciando sesión de video…")
    }

    private fun startFresh(message: String) {
        manualDisconnect = false
        generation++
        val gen = generation
        cancelTimer()
        retryAttempt = 0
        sendCloseToPhone()
        closePeer()
        sessionId = null
        helloSent = false
        helloBlockedUntilMs = 0L
        protocolErrorLabel = null
        receivedCounts.clear()
        _state.update {
            it.copy(
                phase = WearConnectionPhase.CONNECTING,
                message = message,
                control = WearControlState(),
                commandError = null,
                diagnostics = it.diagnostics.copy(
                    helloLabel = "Saludo: sin enviar",
                    receivedLabel = "Recibido: —",
                    errorLabel = null,
                ),
            )
        }
        transport.start()
        startHandshakeNow(gen)
    }

    private fun sendCloseToPhone() {
        val session = sessionId ?: return
        transport.send(
            JSONObject()
                .put("type", "viewer.close")
                .put("session", session),
        )
    }

    private fun startHandshakeNow(gen: Int) {
        if (disposed || manualDisconnect || gen != generation) return
        cancelTimer()
        closePeer()
        val session = UUID.randomUUID().toString()
        sessionId = session
        val sent = transport.send(
            JSONObject()
                .put("type", "viewer.hello")
                .put("session", session),
        )
        helloSent = sent
        updateDiagnostics {
            it.copy(helloLabel = if (sent) "Saludo: enviado" else "Saludo: sin nodo")
        }
        scheduleTimer(if (sent) HELLO_TIMEOUT_MS else RESOLVE_RETRY_MS) {
            if (disposed || manualDisconnect || gen != generation || sessionId != session) {
                return@scheduleTimer
            }
            retryAttempt++
            val message = when {
                sent -> "El teléfono no respondió; reintentando…"
                !_state.value.diagnostics.playServicesOk ->
                    "Google Play Services no disponible en el reloj; Data Layer inactivo."
                else -> "Buscando el teléfono…"
            }
            restartSoon(gen, WearConnectionPhase.CONNECTING, message, 400L)
        }
    }

    private fun handlePhoneAvailable() {
        if (disposed || manualDisconnect) return
        val session = sessionId ?: return
        if (helloSent) return
        if (SystemClock.elapsedRealtime() < helloBlockedUntilMs) return
        val gen = generation
        val sent = transport.send(
            JSONObject()
                .put("type", "viewer.hello")
                .put("session", session),
        )
        if (!sent) return
        helloSent = true
        updateDiagnostics { it.copy(helloLabel = "Saludo: enviado") }
        scheduleTimer(HELLO_TIMEOUT_MS) {
            if (disposed || manualDisconnect || gen != generation || sessionId != session) {
                return@scheduleTimer
            }
            retryAttempt++
            restartSoon(gen, WearConnectionPhase.CONNECTING, "El teléfono no respondió; reintentando…", 400L)
        }
    }

    private fun restartSoon(
        gen: Int,
        phase: WearConnectionPhase,
        message: String,
        delayMs: Long,
    ) {
        if (disposed || manualDisconnect || gen != generation) return
        cancelTimer()
        closePeer()
        sessionId = null
        helloSent = false
        _state.update {
            it.copy(
                phase = phase,
                message = message,
                control = WearControlState(),
                commandError = null,
            )
        }
        scheduleTimer(delayMs) {
            if (disposed || manualDisconnect || gen != generation) return@scheduleTimer
            startHandshakeNow(gen)
        }
    }

    private fun restartFromPeerFailure(message: String) {
        if (disposed || manualDisconnect) return
        setProtocolError(message)
        restartSoon(generation, WearConnectionPhase.NEGOTIATING, message, 300L)
    }

    private fun nextRetryDelayMs(): Long {
        val delay = RETRY_DELAYS_MS[retryAttempt.coerceIn(0, RETRY_DELAYS_MS.lastIndex)]
        retryAttempt = (retryAttempt + 1).coerceAtMost(RETRY_DELAYS_MS.lastIndex + 1)
        return delay
    }

    private fun scheduleNegotiationWatchdog(gen: Int, session: String) {
        scheduleTimer(NEGOTIATION_TIMEOUT_MS) {
            if (disposed || manualDisconnect || gen != generation || sessionId != session) {
                return@scheduleTimer
            }
            if (_state.value.phase == WearConnectionPhase.STREAMING) return@scheduleTimer
            setProtocolError("video: la negociación tardó demasiado")
            restartSoon(
                gen,
                WearConnectionPhase.NEGOTIATING,
                "La negociación de video tardó demasiado; reintentando…",
                300L,
            )
        }
    }

    private fun scheduleTimer(delayMs: Long, action: () -> Unit) {
        cancelTimer()
        val runnable = Runnable {
            timerRunnable = null
            action()
        }
        timerRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelTimer() {
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        timerRunnable = null
    }

    private fun handleTransportMessage(json: JSONObject) {
        if (disposed || manualDisconnect) return
        val gen = generation
        val current = sessionId
        val session = json.optString("session", "").trim()
        when (json.optString("type")) {
            "config" -> {
                if (session.isNotEmpty() && session != current) return
                recordReceived("config")
                protocolErrorLabel = null
                updateDiagnostics {
                    it.copy(
                        helloLabel = "Saludo: respondido",
                        errorLabel = null,
                    )
                }
                val parsed = parseIceServers(json.optJSONArray("iceServers"))
                if (parsed.isNotEmpty()) iceServers = parsed
                if (current != null && session == current) {
                    // El teléfono contestó: ya no es un timeout de hello sino de negociación.
                    scheduleNegotiationWatchdog(gen, session)
                    _state.update {
                        if (it.phase == WearConnectionPhase.STREAMING || it.phase == WearConnectionPhase.REPLACED) it
                        else it.copy(
                            phase = WearConnectionPhase.NEGOTIATING,
                            message = "Negociando video con el teléfono…",
                        )
                    }
                }
            }

            "offer" -> {
                if (current == null || session != current) return
                recordReceived("offer")
                val sdp = jsonRawTextOrNull(json, "sdp")
                if (isUsableSdp(sdp)) {
                    acceptOffer(gen, session, sdp!!)
                } else {
                    Log.w(TAG, "Oferta SDP inválida del teléfono (len=${sdp?.length ?: 0})")
                    restartSoon(
                        gen,
                        WearConnectionPhase.NEGOTIATING,
                        "La oferta de video del teléfono llegó inválida; reintentando…",
                        300L,
                    )
                }
            }

            "candidate" -> {
                if (current == null || session != current) return
                val candidate = json.optString("candidate", "")
                if (candidate.isBlank()) return
                recordReceived("candidate")
                val pc = peerConnection ?: return
                val ice = IceCandidate(
                    jsonTextOrNull(json, "sdpMid"),
                    json.optInt("sdpMLineIndex", 0),
                    candidate,
                )
                if (remoteDescriptionSet) {
                    if (!pc.addIceCandidate(ice)) {
                        Log.w(TAG, "No se pudo agregar un candidato ICE remoto")
                    }
                } else {
                    pendingRemoteCandidates.add(ice)
                }
            }

            "phone.idle" -> {
                if (session.isNotEmpty() && session != current) return
                recordReceived("phone.idle")
                protocolErrorLabel = null
                updateDiagnostics {
                    it.copy(
                        helloLabel = "Saludo: respondido",
                        errorLabel = null,
                    )
                }
                restartSoon(
                    gen,
                    WearConnectionPhase.WAITING_PUBLISHER,
                    "El teléfono no tiene la cámara activa. Abrí CamX en el teléfono.",
                    nextRetryDelayMs(),
                )
            }

            "error" -> {
                if (session.isNotEmpty() && session != current) return
                recordReceived("error")
                updateDiagnostics { it.copy(helloLabel = "Saludo: respondido") }
                val message = jsonTextOrNull(json, "message") ?: "El teléfono reportó un error de video."
                setProtocolError(message)
                restartSoon(gen, WearConnectionPhase.ERROR, message, nextRetryDelayMs())
            }

            "replaced" -> {
                if (session.isNotEmpty() && session != current) return
                recordReceived("replaced")
                generation++
                cancelTimer()
                closePeer()
                sessionId = null
                helloSent = false
                _state.update {
                    it.copy(
                        phase = WearConnectionPhase.REPLACED,
                        message = REPLACED_MESSAGE,
                        control = WearControlState(),
                        commandError = null,
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // WebRTC (lado visor, solo recepción de video + data channel)
    // ---------------------------------------------------------------------

    private fun ensurePeer(): PeerConnection? {
        peerConnection?.let { return it }
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            enableImplicitRollback = true
        }
        val holder = arrayOfNulls<PeerConnection>(1)
        val pc = try {
            factory.createPeerConnection(config, createPeerObserver(holder))
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo crear la conexión WebRTC", t)
            null
        }
        if (pc == null) {
            _state.update {
                it.copy(
                    phase = WearConnectionPhase.ERROR,
                    message = "No se pudo iniciar WebRTC en el reloj.",
                )
            }
            return null
        }
        holder[0] = pc
        peerConnection = pc
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()
        return pc
    }

    private fun closePeer() {
        val channel = dataChannel
        dataChannel = null
        if (channel != null) {
            try {
                channel.unregisterObserver()
            } catch (_: Throwable) {
            }
            try {
                channel.close()
            } catch (_: Throwable) {
            }
            try {
                channel.dispose()
            } catch (_: Throwable) {
            }
        }

        val track = videoTrack
        videoTrack = null
        if (track != null) {
            val currentRenderer = renderer
            if (currentRenderer != null) {
                try {
                    track.removeSink(currentRenderer)
                } catch (_: Throwable) {
                }
            }
        }

        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()
        val pc = peerConnection
        peerConnection = null
        if (pc != null) {
            try {
                pc.close()
            } catch (_: Throwable) {
            }
            try {
                pc.dispose()
            } catch (_: Throwable) {
            }
        }
    }

    private fun createPeerObserver(holder: Array<PeerConnection?>): PeerConnection.Observer =
        object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
            override fun onAddStream(stream: MediaStream?) = Unit
            override fun onRemoveStream(stream: MediaStream?) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onIceCandidateError(event: IceCandidateErrorEvent?) = Unit

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                runOnMain {
                    val owner = holder[0] ?: return@runOnMain
                    if (disposed || peerConnection !== owner) return@runOnMain
                    val activeSession = sessionId ?: return@runOnMain
                    val data = JSONObject()
                        .put("type", "candidate")
                        .put("session", activeSession)
                        .put("candidate", candidate.sdp)
                        .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    candidate.sdpMid?.let { data.put("sdpMid", it) }
                    transport.send(data)
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (newState == null) return
                runOnMain {
                    val owner = holder[0] ?: return@runOnMain
                    if (disposed || peerConnection !== owner) return@runOnMain
                    handlePeerState(newState)
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track() as? VideoTrack ?: return
                runOnMain {
                    val owner = holder[0] ?: return@runOnMain
                    if (disposed || peerConnection !== owner) return@runOnMain
                    attachRemoteVideoTrack(track)
                }
            }

            override fun onDataChannel(channel: DataChannel?) {
                if (channel == null) return
                runOnMain {
                    val owner = holder[0] ?: return@runOnMain
                    if (disposed || peerConnection !== owner) return@runOnMain
                    if (channel.label() != "control") return@runOnMain
                    attachControlChannel(channel)
                }
            }
        }

    private fun handlePeerState(state: PeerConnection.PeerConnectionState) {
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                cancelTimer()
                retryAttempt = 0
                _state.update {
                    it.copy(phase = WearConnectionPhase.STREAMING, message = "Video directo del teléfono")
                }
            }

            PeerConnection.PeerConnectionState.CONNECTING -> {
                _state.update {
                    it.copy(phase = WearConnectionPhase.NEGOTIATING, message = "Conectando video con el teléfono…")
                }
            }

            PeerConnection.PeerConnectionState.NEW -> Unit

            PeerConnection.PeerConnectionState.DISCONNECTED -> {
                _state.update {
                    it.copy(phase = WearConnectionPhase.NEGOTIATING, message = "Conexión inestable; recuperando video…")
                }
                val session = sessionId
                if (session != null) scheduleNegotiationWatchdog(generation, session)
            }

            PeerConnection.PeerConnectionState.FAILED -> {
                restartFromPeerFailure("La conexión de video falló; reintentando…")
            }

            PeerConnection.PeerConnectionState.CLOSED -> Unit
        }
    }

    private fun acceptOffer(gen: Int, session: String, sdp: String) {
        if (disposed || manualDisconnect || gen != generation || sessionId != session) return
        if (remoteDescriptionSet) closePeer()
        val pc = ensurePeer() ?: return
        cancelTimer()
        scheduleNegotiationWatchdog(gen, session)
        _state.update {
            if (it.phase == WearConnectionPhase.REPLACED) it
            else it.copy(phase = WearConnectionPhase.NEGOTIATING, message = "Negociando video con el teléfono…")
        }
        pc.setRemoteDescription(
            object : SdpAdapter() {
                override fun onSetSuccess() {
                    runOnMain {
                        if (disposed || peerConnection !== pc || sessionId != session) return@runOnMain
                        remoteDescriptionSet = true
                        val queued = pendingRemoteCandidates.toList()
                        pendingRemoteCandidates.clear()
                        for (candidate in queued) {
                            if (!pc.addIceCandidate(candidate)) {
                                Log.w(TAG, "No se pudo agregar un candidato ICE pendiente")
                            }
                        }
                        createAndSendAnswer(gen, session, pc)
                    }
                }

                override fun onSetFailure(error: String?) {
                    runOnMain {
                        if (disposed || peerConnection !== pc || sessionId != session) return@runOnMain
                        Log.e(TAG, "No se pudo aplicar la oferta de video: $error")
                        restartSoon(
                            gen,
                            WearConnectionPhase.NEGOTIATING,
                            "No se pudo aceptar la oferta de video; reintentando…",
                            300L,
                        )
                    }
                }
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
    }

    private fun createAndSendAnswer(gen: Int, session: String, pc: PeerConnection) {
        pc.createAnswer(
            object : SdpAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null) return
                    runOnMain {
                        if (disposed || peerConnection !== pc || sessionId != session) return@runOnMain
                        pc.setLocalDescription(
                            object : SdpAdapter() {
                                override fun onSetSuccess() {
                                    runOnMain {
                                        if (disposed || peerConnection !== pc || sessionId != session) {
                                            return@runOnMain
                                        }
                                        val localSdp = pc.localDescription?.description ?: sdp.description
                                        if (!isUsableSdp(localSdp)) {
                                            Log.e(TAG, "Respuesta SDP local inválida (len=${localSdp?.length ?: 0})")
                                            restartSoon(
                                                gen,
                                                WearConnectionPhase.NEGOTIATING,
                                                "No se pudo preparar la respuesta de video; reintentando…",
                                                300L,
                                            )
                                            return@runOnMain
                                        }
                                        Log.d(TAG, "Respuesta SDP lista (len=${localSdp!!.length}, líneas=${localSdp.count { it == '\n' }})")
                                        val sent = transport.send(
                                            JSONObject()
                                                .put("type", "answer")
                                                .put("session", session)
                                                .put("sdp", localSdp),
                                        )
                                        if (!sent) {
                                            restartSoon(
                                                gen,
                                                WearConnectionPhase.CONNECTING,
                                                "No se pudo responder al teléfono; reintentando…",
                                                500L,
                                            )
                                        }
                                    }
                                }

                                override fun onSetFailure(error: String?) {
                                    runOnMain {
                                        if (disposed || peerConnection !== pc || sessionId != session) {
                                            return@runOnMain
                                        }
                                        Log.e(TAG, "No se pudo aplicar la respuesta local: $error")
                                        restartSoon(
                                            gen,
                                            WearConnectionPhase.NEGOTIATING,
                                            "No se pudo preparar la respuesta de video; reintentando…",
                                            300L,
                                        )
                                    }
                                }
                            },
                            sdp,
                        )
                    }
                }

                override fun onCreateFailure(error: String?) {
                    runOnMain {
                        if (disposed || peerConnection !== pc || sessionId != session) return@runOnMain
                        Log.e(TAG, "No se pudo crear la respuesta SDP: $error")
                        restartSoon(
                            gen,
                            WearConnectionPhase.NEGOTIATING,
                            "No se pudo crear la respuesta de video; reintentando…",
                            300L,
                        )
                    }
                }
            },
            MediaConstraints(),
        )
    }

    private fun attachRemoteVideoTrack(track: VideoTrack) {
        val previous = videoTrack
        if (previous != null && previous !== track) {
            val currentRenderer = renderer
            if (currentRenderer != null) {
                try {
                    previous.removeSink(currentRenderer)
                } catch (_: Throwable) {
                }
            }
        }
        videoTrack = track
        track.setEnabled(true)
        val currentRenderer = renderer
        if (currentRenderer != null) {
            try {
                track.addSink(currentRenderer)
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo enlazar el video al renderer", t)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Renderer
    // ---------------------------------------------------------------------

    fun attachRenderer(view: SurfaceViewRenderer) {
        runOnMain {
            if (disposed) return@runOnMain
            val previous = renderer
            if (previous === view) {
                videoTrack?.let { track ->
                    try {
                        track.addSink(view)
                    } catch (_: Throwable) {
                    }
                }
                return@runOnMain
            }
            if (previous != null) {
                videoTrack?.let { track ->
                    try {
                        track.removeSink(previous)
                    } catch (_: Throwable) {
                    }
                }
            }
            renderer = view
            videoTrack?.let { track ->
                try {
                    track.addSink(view)
                } catch (t: Throwable) {
                    Log.w(TAG, "No se pudo enlazar el video al renderer", t)
                }
            }
        }
    }

    fun detachRenderer(view: SurfaceViewRenderer) {
        runOnMain {
            if (renderer !== view) return@runOnMain
            videoTrack?.let { track ->
                try {
                    track.removeSink(view)
                } catch (_: Throwable) {
                }
            }
            renderer = null
        }
    }

    // ---------------------------------------------------------------------
    // DataChannel "control": estado recibido y comandos hacia el teléfono
    // ---------------------------------------------------------------------

    private fun attachControlChannel(channel: DataChannel) {
        val previous = dataChannel
        if (previous != null && previous !== channel) {
            try {
                previous.unregisterObserver()
            } catch (_: Throwable) {
            }
            try {
                previous.close()
            } catch (_: Throwable) {
            }
            try {
                previous.dispose()
            } catch (_: Throwable) {
            }
        }
        dataChannel = channel
        channel.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit

                override fun onStateChange() {
                    val isOpen = channel.state() == DataChannel.State.OPEN
                    runOnMain {
                        if (disposed || dataChannel !== channel) return@runOnMain
                        if (isOpen) requestPhoneState()
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (buffer.binary) return
                    val data = buffer.data
                    val bytes = ByteArray(data.remaining())
                    data.get(bytes)
                    val text = String(bytes, Charsets.UTF_8)
                    runOnMain {
                        if (disposed || dataChannel !== channel) return@runOnMain
                        handleControlMessage(text)
                    }
                }
            },
        )
        if (channel.state() == DataChannel.State.OPEN) {
            requestPhoneState()
        }
    }

    private fun requestPhoneState() {
        sendControl(JSONObject().put("type", "state.request"))
    }

    private fun handleControlMessage(text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return
        }
        when (json.optString("type")) {
            "recording.state" -> {
                val control = parseControlStateMessage(json, SystemClock.elapsedRealtime())
                _state.update { it.copy(control = control) }
            }

            "command.error" -> {
                val message = jsonTextOrNull(json, "message") ?: "El teléfono rechazó el comando."
                _state.update { it.copy(commandError = message) }
            }
        }
    }

    private fun sendControl(payload: JSONObject): Boolean {
        val channel = dataChannel ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false
        return try {
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo enviar el comando por el canal de control", t)
            false
        }
    }

    private fun sendCommand(payload: JSONObject): Boolean {
        if (disposed) return false
        if (!sendControl(payload)) {
            _state.update { it.copy(commandError = "Sin conexión de control con el teléfono.") }
            return false
        }
        _state.update { if (it.commandError == null) it else it.copy(commandError = null) }
        return true
    }

    fun startRecording(): Boolean {
        if (!_state.value.control.canStart) return false
        return sendCommand(JSONObject().put("type", "record.start"))
    }

    fun pauseRecording(): Boolean {
        if (!_state.value.control.canPause) return false
        return sendCommand(JSONObject().put("type", "record.pause"))
    }

    fun resumeRecording(): Boolean {
        if (!_state.value.control.canResume) return false
        return sendCommand(JSONObject().put("type", "record.resume"))
    }

    fun stopRecording(): Boolean {
        if (!_state.value.control.canStop) return false
        return sendCommand(JSONObject().put("type", "record.stop"))
    }

    fun takePhoto(): Boolean {
        if (!_state.value.control.canTakePhoto) return false
        return sendCommand(JSONObject().put("type", "camera.photo"))
    }

    /**
     * Ajusta el zoom de forma optimista: valida/clampa contra min/max del
     * estado recibido, actualiza la UI al instante y envía camera.zoom. Si el
     * canal no está abierto, revierte el valor y avisa el error.
     */
    fun setZoom(ratio: Float): Boolean {
        if (disposed || ratio.isNaN() || ratio.isInfinite()) return false
        val control = _state.value.control
        if (!control.canZoom) return false
        val clamped = ratio.coerceIn(control.zoomMin, control.zoomMax)
        val previous = control.zoomRatio
        if (abs(clamped - previous) < 0.001f) return true
        _state.update {
            it.copy(control = it.control.copy(zoomRatio = clamped), commandError = null)
        }
        val sent = sendControl(
            JSONObject()
                .put("type", "camera.zoom")
                .put("ratio", clamped.toDouble()),
        )
        if (!sent) {
            _state.update {
                it.copy(
                    control = it.control.copy(zoomRatio = previous),
                    commandError = "Sin conexión de control con el teléfono.",
                )
            }
            return false
        }
        return true
    }

    fun toggleControls() {
        _state.update { it.copy(controlOpen = !it.controlOpen) }
    }

    fun setControlsOpen(open: Boolean) {
        _state.update { if (it.controlOpen == open) it else it.copy(controlOpen = open) }
    }

    fun clearCommandError() {
        _state.update { if (it.commandError == null) it else it.copy(commandError = null) }
    }

    // ---------------------------------------------------------------------
    // Liberación
    // ---------------------------------------------------------------------

    fun dispose() {
        if (disposed) return
        disposed = true
        manualDisconnect = true
        generation++
        cancelTimer()
        runOnMain {
            closePeer()
            transport.listener = null
            transport.stop()
            try {
                factory.dispose()
            } catch (_: Throwable) {
            }
            try {
                eglBase.release()
            } catch (_: Throwable) {
            }
            _state.value = WearViewerState()
        }
    }

    // ---------------------------------------------------------------------
    // Utilidades
    // ---------------------------------------------------------------------

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private companion object {
        const val TAG = "CamXWearViewer"
        const val HELLO_TIMEOUT_MS = 8_000L
        const val RESOLVE_RETRY_MS = 2_000L
        const val NEGOTIATION_TIMEOUT_MS = 15_000L
        val RETRY_DELAYS_MS = longArrayOf(1_500L, 3_000L, 5_000L, 8_000L)
        val DEFAULT_STUN_URLS = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun.cloudflare.com:3478",
        )
        const val REPLACED_MESSAGE =
            "Otro reloj tomó la sesión con el teléfono. Tocá Reconectar para volver a enlazar."
    }
}

internal fun parseIceServers(array: JSONArray?): List<PeerConnection.IceServer> {
    if (array == null) return emptyList()
    val result = mutableListOf<PeerConnection.IceServer>()
    for (i in 0 until array.length()) {
        val item = array.optJSONObject(i) ?: continue
        val urls = mutableListOf<String>()
        when (val urlsField = item.opt("urls")) {
            is String -> if (urlsField.isNotBlank()) urls.add(urlsField.trim())
            is JSONArray -> {
                for (j in 0 until urlsField.length()) {
                    val url = urlsField.optString(j, "").trim()
                    if (url.isNotBlank()) urls.add(url)
                }
            }
        }
        if (urls.isEmpty()) continue
        val builder = PeerConnection.IceServer.builder(urls)
        val username = item.optString("username", "").trim()
        val credential = item.optString("credential", "").trim()
        if (username.isNotEmpty()) builder.setUsername(username)
        if (credential.isNotEmpty()) builder.setPassword(credential)
        result.add(builder.createIceServer())
    }
    return result
}
