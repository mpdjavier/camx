package com.camx.app.stream

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.camx.app.StreamStateStore
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame

/**
 * Enlace directo teléfono ↔ reloj Wear OS, sin PC de por medio.
 *
 * La señalización viaja por Wear Data Layer (`MessageClient` en
 * `/camx/wear/link`) y el video/control por un WebRTC P2P propio (mismo
 * `WebRtcEngine` que usa la PC, con STUN por defecto). El teléfono puede
 * atender a la PC y al reloj a la vez: cada manager tiene su propio motor y
 * ambos reciben el mismo frame desde `CameraPipeline`.
 *
 * Mensajes reloj → teléfono: `viewer.hello {session}`, `answer {session, sdp}`,
 * `candidate {session, candidate, sdpMLineIndex, sdpMid?}`, `viewer.close {session}`.
 * Mensajes teléfono → reloj: `config {session, iceServers}`, `offer {session, sdp}`,
 * `candidate {...}`, `replaced {session}`, `phone.idle {session}`,
 * `error {session, message}`.
 */
class WearLinkManager(
    context: Context,
    private val stateStore: StreamStateStore,
    private val onFrameConsumerChanged: (((VideoFrame) -> Unit)?) -> Unit,
    private val onCommand: (ControlCommand) -> String?,
    private val onTakePhoto: () -> String?,
    private val onSetZoom: (Float) -> String?,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val messageClient: MessageClient? = try {
        Wearable.getMessageClient(appContext)
    } catch (t: Throwable) {
        Log.w(TAG, "Wear Data Layer no disponible en el teléfono", t)
        null
    }

    private val defaultIceServers: List<PeerConnection.IceServer> =
        DEFAULT_STUN_URLS.map { url -> PeerConnection.IceServer.builder(listOf(url)).createIceServer() }

    private var engine: WebRtcEngine? = null
    private var started = false
    private var stopped = false
    private var targetNodeId: String? = null
    private var currentSession: String? = null
    private var dataChannelOpen = false

    private val engineListener = object : WebRtcEngine.Listener {
        override fun onLocalDescription(description: SessionDescription) {
            if (stopped) return
            val node = targetNodeId ?: return
            val session = currentSession ?: return
            val sent = sendToWatch(
                node,
                JSONObject()
                    .put("type", TYPE_OFFER)
                    .put("session", session)
                    .put("sdp", description.description),
            )
            if (!sent) Log.w(TAG, "No se pudo enviar la oferta WebRTC al reloj")
        }

        override fun onLocalIceCandidate(candidate: IceCandidate) {
            if (stopped) return
            val node = targetNodeId ?: return
            val session = currentSession ?: return
            val data = JSONObject()
                .put("type", TYPE_CANDIDATE)
                .put("session", session)
                .put("candidate", candidate.sdp)
                .put("sdpMLineIndex", candidate.sdpMLineIndex)
            candidate.sdpMid?.let { data.put("sdpMid", it) }
            sendToWatch(node, data)
        }

        override fun onConnectionState(state: PeerConnection.PeerConnectionState) {
            if (stopped) return
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED ->
                    Log.d(TAG, "Video directo con el reloj conectado")

                PeerConnection.PeerConnectionState.FAILED -> {
                    val node = targetNodeId
                    val session = currentSession
                    if (node != null && session != null) {
                        sendToWatch(node, errorMessage(session, "La conexión de video con el teléfono falló."))
                    }
                    closeViewerSession()
                }

                PeerConnection.PeerConnectionState.DISCONNECTED ->
                    Log.d(TAG, "Conexión de video con el reloj inestable")

                else -> Unit
            }
        }

        override fun onDataChannelState(state: DataChannel.State) {
            if (stopped) return
            dataChannelOpen = state == DataChannel.State.OPEN
            if (dataChannelOpen) pushState()
        }

        override fun onControlMessage(text: String) {
            if (stopped) return
            processControlMessage(
                text = text,
                onStateRequest = { pushState() },
                onSetZoom = onSetZoom,
                onTakePhoto = onTakePhoto,
                onCommand = onCommand,
                sendError = { command, message -> sendCommandError(command, message) },
            )
        }

        override fun onEngineError(message: String) {
            if (stopped) return
            Log.w(TAG, "Error WebRTC del enlace con el reloj: $message")
            val node = targetNodeId
            val session = currentSession
            if (node != null && session != null) {
                sendToWatch(node, errorMessage(session, "Error de video en el teléfono: $message"))
            }
        }
    }

    fun start() {
        if (started || stopped) return
        started = true
        WearLinkRegistry.register(this)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        started = false
        WearLinkRegistry.unregister(this)
        val cleanup = Runnable {
            val node = targetNodeId
            val session = currentSession
            if (node != null && session != null && messageClient != null) {
                sendToWatch(node, idleMessage(session))
            }
            closeViewerSession()
            disposeEngine()
            mainHandler.removeCallbacksAndMessages(null)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup.run()
        } else {
            mainHandler.post(cleanup)
        }
    }

    fun isActive(): Boolean = started && !stopped

    /**
     * Recibe un mensaje del reloj (desde `WearLinkService`). Seguro de llamar
     * desde cualquier hilo.
     */
    fun handleWatchMessage(nodeId: String, data: ByteArray) {
        if (stopped || !started) return
        val json = try {
            JSONObject(String(data, Charsets.UTF_8))
        } catch (_: Throwable) {
            return
        }
        runOnMain {
            if (stopped || !started) return@runOnMain
            handleWatchJson(nodeId, json)
        }
    }

    /** Envía el estado actual de grabación/zoom/foto si el canal de control está abierto. */
    fun pushState() {
        if (stopped || !started || !dataChannelOpen) return
        val eng = engine ?: return
        eng.sendControlMessage(buildControlStateJson(stateStore.state.value))
    }

    private fun handleWatchJson(nodeId: String, json: JSONObject) {
        val type = json.optString("type")
        val session = json.optString("session", "").trim()
        Log.d(TAG, "Mensaje del reloj: $type (sesión $session, nodo $nodeId)")
        when (type) {
            TYPE_HELLO -> {
                if (session.isEmpty()) return
                startViewerSession(nodeId, session)
            }

            TYPE_ANSWER -> {
                if (!isCurrentSession(nodeId, session)) return
                val rawSdp = jsonSdpOrNull(json)
                val sdp = rawSdp?.let { normalizeRemoteSdpForWebRtc(it) }
                if (sdp == null) {
                    Log.w(TAG, "Respuesta SDP inválida del reloj (len=${rawSdp?.length ?: 0})")
                    return
                }
                Log.d(TAG, "Respuesta SDP del reloj recibida (len=${sdp.length}, líneas=${sdp.count { it == '\n' }})")
                engine?.handleRemoteAnswer(sdp)
            }

            TYPE_CANDIDATE -> {
                if (!isCurrentSession(nodeId, session)) return
                val candidate = json.optString("candidate", "").trim()
                if (candidate.isEmpty()) return
                val sdpMid = if (json.has("sdpMid") && !json.isNull("sdpMid")) {
                    json.optString("sdpMid")
                } else {
                    null
                }
                val mLineIndex = json.optInt("sdpMLineIndex", 0)
                engine?.addRemoteIceCandidate(IceCandidate(sdpMid, mLineIndex, candidate))
            }

            TYPE_CLOSE -> {
                if (!isCurrentSession(nodeId, session)) return
                closeViewerSession()
            }
        }
    }

    private fun isCurrentSession(nodeId: String, session: String): Boolean =
        session.isNotEmpty() && nodeId == targetNodeId && session == currentSession

    private fun startViewerSession(nodeId: String, session: String) {
        Log.d(TAG, "Sesión de reloj $session desde nodo $nodeId")
        val previousNode = targetNodeId
        val previousSession = currentSession
        if (previousNode != null && previousSession != null && previousNode != nodeId) {
            // Otro reloj tomó el enlace: avisamos al anterior para que no reintente en bucle.
            sendToWatch(previousNode, replacedMessage(previousSession))
        }
        closeViewerSession()
        targetNodeId = nodeId
        currentSession = session

        val eng = try {
            ensureEngine()
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo inicializar WebRTC para el reloj", t)
            sendToWatch(nodeId, errorMessage(session, "No se pudo iniciar WebRTC en el teléfono."))
            closeViewerSession()
            return
        }
        sendToWatch(
            nodeId,
            JSONObject()
                .put("type", TYPE_CONFIG)
                .put("session", session)
                .put("iceServers", defaultIceServersJson()),
        )
        onFrameConsumerChanged { frame -> eng.pushFrame(frame) }
        try {
            eng.createOfferSession()
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo crear la oferta WebRTC para el reloj", t)
            sendToWatch(nodeId, errorMessage(session, "No se pudo crear la oferta de video."))
            closeViewerSession()
        }
    }

    private fun closeViewerSession() {
        dataChannelOpen = false
        targetNodeId = null
        currentSession = null
        onFrameConsumerChanged(null)
        engine?.closeSession()
    }

    private fun sendCommandError(command: String, message: String) {
        if (!dataChannelOpen) return
        val payload = JSONObject()
            .put("type", "command.error")
            .put("command", command)
            .put("message", message)
        engine?.sendControlMessage(payload.toString())
    }

    private fun ensureEngine(): WebRtcEngine {
        engine?.let { return it }
        val created = WebRtcEngine(appContext)
        created.listener = engineListener
        created.setIceServers(defaultIceServers)
        engine = created
        return created
    }

    private fun disposeEngine() {
        val eng = engine
        engine = null
        if (eng != null) {
            eng.listener = null
            eng.dispose()
        }
    }

    private fun sendToWatch(nodeId: String, payload: JSONObject): Boolean {
        val client = messageClient ?: return false
        val type = payload.optString("type", "?")
        return try {
            client.sendMessage(nodeId, PATH, payload.toString().toByteArray(Charsets.UTF_8))
                .addOnSuccessListener {
                    Log.d(TAG, "Enviado $type al reloj ($nodeId)")
                }
                .addOnFailureListener { error ->
                    Log.w(TAG, "No se pudo enviar $type al reloj ($nodeId): ${error.message ?: error.javaClass.simpleName}", error)
                }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo enviar mensaje al reloj", t)
            false
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        const val PATH = "/camx/wear/link"
        const val CAPABILITY = "camx_phone"
        const val TYPE_HELLO = "viewer.hello"
        const val TYPE_ANSWER = "answer"
        const val TYPE_CANDIDATE = "candidate"
        const val TYPE_CLOSE = "viewer.close"
        const val TYPE_CONFIG = "config"
        const val TYPE_OFFER = "offer"
        const val TYPE_REPLACED = "replaced"
        const val TYPE_IDLE = "phone.idle"
        const val TYPE_ERROR = "error"

        val DEFAULT_STUN_URLS = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun.cloudflare.com:3478",
        )

        internal fun idleMessage(session: String?): JSONObject = JSONObject()
            .put("type", TYPE_IDLE)
            .apply { if (!session.isNullOrBlank()) put("session", session) }

        internal fun errorMessage(session: String?, message: String): JSONObject = JSONObject()
            .put("type", TYPE_ERROR)
            .apply { if (!session.isNullOrBlank()) put("session", session) }
            .put("message", message)

        internal fun replacedMessage(session: String?): JSONObject = JSONObject()
            .put("type", TYPE_REPLACED)
            .apply { if (!session.isNullOrBlank()) put("session", session) }

        internal fun defaultIceServersJson(): JSONArray {
            val array = JSONArray()
            for (url in DEFAULT_STUN_URLS) {
                array.put(JSONObject().put("urls", JSONArray().put(url)))
            }
            return array
        }

        private const val TAG = "CamXWearLink"
    }
}

/**
 * Registro global del enlace Wear activo para que `WearLinkService` (que el
 * sistema puede instanciar por separado) entregue los mensajes al manager del
 * `StreamingService` en curso.
 */
object WearLinkRegistry {
    @Volatile
    private var active: WearLinkManager? = null

    fun register(manager: WearLinkManager) {
        active = manager
    }

    fun unregister(manager: WearLinkManager) {
        if (active === manager) active = null
    }

    fun active(): WearLinkManager? = active?.takeIf { it.isActive() }
}
