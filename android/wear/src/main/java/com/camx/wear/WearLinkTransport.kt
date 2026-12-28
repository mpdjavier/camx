package com.camx.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject

/**
 * Estado del transporte Wear Data Layer que se muestra en el reloj para
 * diagnosticar por qué no llega a conectar (GMS, nodo del teléfono, error).
 */
data class WearTransportStatus(
    val playServicesOk: Boolean,
    val playServicesLabel: String,
    val nodeId: String? = null,
    val nodeSource: String? = null,
    val connectedNodeCount: Int? = null,
    val capabilityNodeCount: Int? = null,
    val lastError: String? = null,
)

/**
 * Transporte de señalización reloj → teléfono por Wear Data Layer
 * (`MessageClient`), sin servidor de PC ni WebSocket.
 *
 * Busca el nodo del teléfono por la capacidad `camx_phone` y, en paralelo,
 * por los nodos conectados del Data Layer. Mantiene la búsqueda activa
 * (escucha de capacidad + sondeo periódico) por si el teléfono o la
 * capacidad aparecen después de abrir la app. Informa el estado del
 * transporte al cliente para mostrarlo en pantalla y en logcat.
 * El video y el control viajan por WebRTC directo entre reloj y teléfono.
 */
class WearLinkTransport(context: Context) {
    interface Listener {
        fun onMessage(payload: JSONObject)
        fun onPhoneAvailable()
        fun onStatusChanged(status: WearTransportStatus)
        fun onSendFailed(payload: JSONObject, error: String)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val playServicesOk: Boolean
    private val playServicesLabel: String

    private val messageClient: MessageClient? = try {
        Wearable.getMessageClient(appContext)
    } catch (t: Throwable) {
        Log.w(TAG, "Wear Data Layer no disponible en el reloj", t)
        null
    }
    private val capabilityClient: CapabilityClient? = try {
        Wearable.getCapabilityClient(appContext)
    } catch (t: Throwable) {
        Log.w(TAG, "CapabilityClient no disponible en el reloj", t)
        null
    }
    private val nodeClient: NodeClient? = try {
        Wearable.getNodeClient(appContext)
    } catch (t: Throwable) {
        Log.w(TAG, "NodeClient no disponible en el reloj", t)
        null
    }

    var listener: Listener? = null

    @Volatile
    private var listening = false

    @Volatile
    private var phoneNodeId: String? = null
    private var nodeSource: String? = null
    private var connectedNodeCount: Int? = null
    private var capabilityNodeCount: Int? = null
    private var lastError: String? = null
    private var lastStatusKey: String? = null

    private val messageListener = MessageClient.OnMessageReceivedListener { event ->
        if (event.path != PATH) return@OnMessageReceivedListener
        val source = event.sourceNodeId
        val text = try {
            String(event.data ?: return@OnMessageReceivedListener, Charsets.UTF_8)
        } catch (_: Throwable) {
            return@OnMessageReceivedListener
        }
        val json = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return@OnMessageReceivedListener
        }
        Log.d(TAG, "Mensaje recibido del teléfono: ${json.optString("type")} (de $source)")
        mainHandler.post {
            if (!listening) return@post
            if (!source.isNullOrBlank() && phoneNodeId.isNullOrBlank()) {
                phoneNodeId = source
                nodeSource = "remitente"
                lastError = null
                notifyStatus()
            }
            listener?.onMessage(json)
        }
    }

    private val capabilityListener = object : CapabilityClient.OnCapabilityChangedListener {
        override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
            if (!listening || capabilityInfo.name != CAPABILITY_PHONE) return
            handleCapabilityNodes(capabilityInfo.nodes)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!listening) return
            resolvePhoneNode()
            val delay = if (phoneNodeId.isNullOrBlank()) POLL_UNRESOLVED_MS else POLL_RESOLVED_MS
            mainHandler.postDelayed(this, delay)
        }
    }

    init {
        val check = checkPlayServices()
        playServicesOk = check.first
        playServicesLabel = check.second
    }

    fun start() {
        if (listening) return
        listening = true
        lastError = null
        lastStatusKey = null
        val client = messageClient
        if (client != null) {
            try {
                client.addListener(messageListener)
                    .addOnSuccessListener { Log.d(TAG, "Escuchando mensajes Wear en $PATH") }
                    .addOnFailureListener { error ->
                        recordError("escuchar: ${describe(error)}")
                    }
            } catch (t: Throwable) {
                recordError("escuchar: ${describe(t)}")
            }
        } else {
            lastError = "Data Layer no disponible"
        }
        capabilityClient?.let { capability ->
            try {
                capability.addListener(capabilityListener, CAPABILITY_PHONE)
                    .addOnFailureListener { error ->
                        Log.w(TAG, "No se pudo escuchar la capacidad $CAPABILITY_PHONE", error)
                    }
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo escuchar la capacidad $CAPABILITY_PHONE", t)
            }
        }
        notifyStatus()
        resolvePhoneNode()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, POLL_UNRESOLVED_MS)
    }

    fun stop() {
        if (!listening) return
        listening = false
        mainHandler.removeCallbacks(pollRunnable)
        phoneNodeId = null
        nodeSource = null
        connectedNodeCount = null
        capabilityNodeCount = null
        lastError = null
        lastStatusKey = null
        try {
            messageClient?.removeListener(messageListener)
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo dejar de escuchar los mensajes del teléfono", t)
        }
        try {
            capabilityClient?.removeListener(capabilityListener, CAPABILITY_PHONE)
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo dejar de escuchar la capacidad $CAPABILITY_PHONE", t)
        }
    }

    /**
     * Envía un mensaje JSON al teléfono. Devuelve false si todavía no se
     * conoce el nodo (dispara la búsqueda) o si Data Layer no está disponible.
     * Si el envío falla después de encolarse, se avisa por `onSendFailed`.
     */
    fun send(payload: JSONObject): Boolean {
        if (!listening) return false
        val client = messageClient ?: return false
        val node = phoneNodeId
        if (node.isNullOrBlank()) {
            resolvePhoneNode()
            return false
        }
        val type = payload.optString("type", "?")
        return try {
            client.sendMessage(node, PATH, payload.toString().toByteArray(Charsets.UTF_8))
                .addOnSuccessListener {
                    Log.d(TAG, "Enviado $type al teléfono ($node)")
                    if (lastError != null) {
                        lastError = null
                        notifyStatus()
                    }
                }
                .addOnFailureListener { error ->
                    val reason = describe(error)
                    Log.w(TAG, "No se pudo enviar $type al teléfono ($node): $reason")
                    lastError = "envío $type: $reason"
                    if (phoneNodeId == node) {
                        phoneNodeId = null
                        nodeSource = null
                    }
                    notifyStatus()
                    mainHandler.post {
                        if (listening) listener?.onSendFailed(payload, reason)
                    }
                    resolvePhoneNode()
                }
            true
        } catch (t: Throwable) {
            val reason = describe(t)
            Log.w(TAG, "No se pudo enviar mensaje al teléfono: $reason", t)
            lastError = "envío $type: $reason"
            notifyStatus()
            false
        }
    }

    private fun resolvePhoneNode() {
        if (!listening) return
        resolveCapability()
        resolveConnectedNodes()
    }

    private fun resolveCapability() {
        val capability = capabilityClient ?: return
        try {
            capability.getCapability(CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE)
                .addOnSuccessListener { info ->
                    mainHandler.post { if (listening) handleCapabilityNodes(info.nodes) }
                }
                .addOnFailureListener { error ->
                    mainHandler.post {
                        if (!listening) return@post
                        recordError("capacidad: ${describe(error)}")
                        resolveConnectedNodes()
                    }
                }
        } catch (t: Throwable) {
            recordError("capacidad: ${describe(t)}")
            resolveConnectedNodes()
        }
    }

    private fun handleCapabilityNodes(nodes: Collection<Node>) {
        if (!listening) return
        val count = nodes.size
        capabilityNodeCount = count
        val node = nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull()
        if (node != null) {
            val source = if (node.isNearby) "capacidad, cercano" else "capacidad"
            setPhoneNode(node.id, source)
        } else {
            if (nodeSource?.startsWith("capacidad") == true) {
                phoneNodeId = null
                nodeSource = null
            }
            notifyStatus()
            resolveConnectedNodes()
        }
    }

    private fun resolveConnectedNodes() {
        val client = nodeClient ?: return
        try {
            client.connectedNodes
                .addOnSuccessListener { nodes ->
                    mainHandler.post { if (listening) handleConnectedNodes(nodes) }
                }
                .addOnFailureListener { error ->
                    mainHandler.post {
                        if (listening) recordError("nodos: ${describe(error)}")
                    }
                }
        } catch (t: Throwable) {
            recordError("nodos: ${describe(t)}")
        }
    }

    private fun handleConnectedNodes(nodes: Collection<Node>) {
        if (!listening) return
        connectedNodeCount = nodes.size
        val node = nodes.firstOrNull()
        if (node != null) {
            if (phoneNodeId.isNullOrBlank()) {
                setPhoneNode(node.id, "nodos conectados")
            } else {
                notifyStatus()
            }
        } else {
            if (nodeSource != null && !nodeSource!!.startsWith("capacidad")) {
                phoneNodeId = null
                nodeSource = null
            }
            notifyStatus()
        }
    }

    private fun setPhoneNode(nodeId: String, source: String) {
        val changed = phoneNodeId != nodeId
        phoneNodeId = nodeId
        nodeSource = source
        lastError = null
        Log.d(TAG, "Nodo del teléfono resuelto: $nodeId (fuente: $source)")
        notifyStatus()
        if (changed) {
            mainHandler.post {
                if (listening) listener?.onPhoneAvailable()
            }
        }
    }

    private fun recordError(message: String) {
        if (lastError != message) {
            Log.w(TAG, message)
            lastError = message
        }
        notifyStatus()
    }

    private fun notifyStatus() {
        val status = WearTransportStatus(
            playServicesOk = playServicesOk,
            playServicesLabel = playServicesLabel,
            nodeId = phoneNodeId,
            nodeSource = nodeSource,
            connectedNodeCount = connectedNodeCount,
            capabilityNodeCount = capabilityNodeCount,
            lastError = lastError,
        )
        val key = status.toString()
        if (key == lastStatusKey) return
        lastStatusKey = key
        mainHandler.post {
            if (listening) listener?.onStatusChanged(status)
        }
    }

    private fun checkPlayServices(): Pair<Boolean, String> {
        return try {
            val code = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext)
            when (code) {
                ConnectionResult.SUCCESS -> true to "GMS: OK"
                ConnectionResult.SERVICE_MISSING -> false to "GMS: no instalado"
                ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED -> false to "GMS: actualizar"
                ConnectionResult.SERVICE_DISABLED -> false to "GMS: desactivado"
                ConnectionResult.SERVICE_INVALID -> false to "GMS: inválido"
                else -> false to "GMS: error $code"
            }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo comprobar Google Play Services", t)
            false to "GMS: no disponible"
        }
    }

    @Suppress("DEPRECATION")
    private fun describe(error: Throwable): String {
        val text = if (error is ApiException) {
            val status = error.statusMessage?.takeIf { it.isNotBlank() }
            if (status != null) "ApiException ${error.statusCode}: $status" else "ApiException ${error.statusCode}"
        } else {
            error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        }
        return text.replace(Regex("\\s+"), " ").take(80)
    }

    companion object {
        const val PATH = "/camx/wear/link"
        const val CAPABILITY_PHONE = "camx_phone"
        private const val TAG = "CamXWearTransport"
        private const val POLL_UNRESOLVED_MS = 2_500L
        private const val POLL_RESOLVED_MS = 10_000L
    }
}
