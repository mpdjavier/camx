package com.camx.app.stream

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONObject

/**
 * Recibe los mensajes Wear Data Layer del reloj (`/camx/wear/link`).
 *
 * Si el `StreamingService` está activo, delega en su `WearLinkManager`. Si la
 * cámara no está encendida, responde `phone.idle` al reloj para que muestre
 * que el teléfono está inactivo y reintente cuando se abra CamX.
 */
class WearLinkService : WearableListenerService() {

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != WearLinkManager.PATH) return
        val nodeId = messageEvent.sourceNodeId
        if (nodeId.isNullOrBlank()) return
        val data = messageEvent.data ?: return
        Log.d(TAG, "Mensaje Wear recibido de $nodeId (${data.size} bytes)")

        val manager = WearLinkRegistry.active()
        if (manager != null) {
            manager.handleWatchMessage(nodeId, data)
            return
        }
        Log.d(TAG, "Mensaje del reloj sin sesión de cámara activa; respondiendo phone.idle")
        respondPhoneIdle(nodeId, data)
    }

    private fun respondPhoneIdle(nodeId: String, data: ByteArray) {
        val hello = try {
            JSONObject(String(data, Charsets.UTF_8))
        } catch (_: Throwable) {
            return
        }
        if (hello.optString("type") != WearLinkManager.TYPE_HELLO) return
        val session = hello.optString("session", "").trim().takeIf { it.isNotEmpty() }
        val reply = WearLinkManager.idleMessage(session).toString().toByteArray(Charsets.UTF_8)
        try {
            Wearable.getMessageClient(applicationContext)
                .sendMessage(nodeId, WearLinkManager.PATH, reply)
                .addOnFailureListener { error ->
                    Log.w(TAG, "No se pudo avisar phone.idle al reloj", error)
                }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo avisar phone.idle al reloj", t)
        }
    }

    private companion object {
        const val TAG = "CamXWearLinkSvc"
    }
}
