package com.camx.app.stream

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.camx.app.PcSettings
import com.camx.app.describeSignalingFailure
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Conexión WebSocket de señalización hacia la PC.
 *
 * No transporta video: solo oferta/respuesta SDP y candidatos ICE. Si la PC no
 * está disponible, reintenta con backoff mientras el servicio siga activo; la
 * captura y la grabación local no dependen de esta conexión.
 */
class SignalingClient(
    private val onOpen: () -> Unit,
    private val onMessage: (JSONObject) -> Unit,
    private val onDisconnected: (String) -> Unit,
    private val onConnecting: (endpoint: String, attempt: Int) -> Unit = { _, _ -> },
    private val onReconnectScheduled: (attempt: Int, delayMs: Long) -> Unit = { _, _ -> },
) {
    private val handler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var settings: PcSettings? = null
    private var webSocket: WebSocket? = null
    private var generation = 0
    private var stopped = true
    private var reconnectAttempt = 0
    private var totalAttempts = 0
    private var reconnectRunnable: Runnable? = null

    fun connect(newSettings: PcSettings) {
        if (!newSettings.isConfigured) return
        generation++
        cancelCurrent()
        settings = newSettings
        stopped = false
        reconnectAttempt = 0
        totalAttempts = 0
        open(generation)
    }

    fun disconnect() {
        stopped = true
        generation++
        settings = null
        cancelCurrent()
    }

    fun sendSignal(data: JSONObject): Boolean {
        val ws = webSocket ?: return false
        val message = JSONObject()
            .put("type", "signal")
            .put("data", data)
        return try {
            ws.send(message.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo enviar señalización", t)
            false
        }
    }

    fun requestViewer(): Boolean {
        val ws = webSocket ?: return false
        return try {
            ws.send(JSONObject().put("type", "viewer-request").toString())
        } catch (t: Throwable) {
            false
        }
    }

    private fun cancelCurrent() {
        handler.removeCallbacksAndMessages(null)
        reconnectRunnable = null
        val ws = webSocket
        webSocket = null
        if (ws != null) {
            try {
                ws.close(1000, "bye")
            } catch (_: Throwable) {
            }
            try {
                ws.cancel()
            } catch (_: Throwable) {
            }
        }
    }

    private fun open(gen: Int) {
        val current = settings ?: return
        if (stopped || gen != generation) return

        // OkHttp hace el upgrade a WebSocket usando una URL http/https (ws/wss).
        val wsUrl = current.toSignalingHttpUrl()
        if (wsUrl == null) {
            post {
                if (gen == generation && !stopped) {
                    onDisconnected("Dirección de PC inválida.")
                }
            }
            return
        }

        totalAttempts += 1
        val attempt = totalAttempts
        val displayUrl = wsUrl.newBuilder()
            .removeAllQueryParameters("token")
            .build()
            .toString()
            .replaceFirst("http://", "ws://")
            .replaceFirst("https://", "wss://")
        post {
            if (gen == generation && !stopped) onConnecting(displayUrl, attempt)
        }

        val request = Request.Builder().url(wsUrl).build()
        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    post {
                        if (gen == generation && !stopped && this@SignalingClient.webSocket === webSocket) {
                            reconnectAttempt = 0
                            onOpen()
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    post {
                        if (gen != generation || stopped || this@SignalingClient.webSocket !== webSocket) {
                            return@post
                        }
                        try {
                            onMessage(JSONObject(text))
                        } catch (t: Throwable) {
                            Log.w(TAG, "Mensaje de señalización inválido", t)
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    try {
                        // Se responde con el mismo código para conservar el motivo en onClosed
                        // (por ejemplo 4001 cuando otra conexión reemplaza a esta).
                        webSocket.close(code, reason)
                    } catch (_: Throwable) {
                        try {
                            webSocket.close(1000, null)
                        } catch (_: Throwable) {
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val detail = when {
                        code == 4001 -> "Otra conexión de CamX reemplazó a este teléfono."
                        reason.isNotBlank() -> reason
                        else -> "La PC cerró la conexión (código $code)."
                    }
                    handleDisconnect(webSocket, gen, detail)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val detail = describeSignalingFailure(response?.code, t.javaClass.simpleName, t.message)
                    Log.w(TAG, "Fallo de señalización: $detail (${t.javaClass.simpleName}: ${t.message})")
                    handleDisconnect(webSocket, gen, detail)
                }
            },
        )
        webSocket = ws
    }

    private fun handleDisconnect(ws: WebSocket, gen: Int, reason: String) {
        post {
            if (gen != generation || stopped || webSocket !== ws) return@post
            webSocket = null
            onDisconnected(reason)
            scheduleReconnect(gen)
        }
    }

    private fun scheduleReconnect(gen: Int) {
        if (stopped || gen != generation || settings == null) return
        val exponent = reconnectAttempt.coerceIn(0, 4)
        val delayMs = when {
            reconnectAttempt == 0 -> 1_000L
            reconnectAttempt == 1 -> 2_000L
            reconnectAttempt == 2 -> 4_000L
            reconnectAttempt == 3 -> 8_000L
            else -> 10_000L
        }
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(5)
        Log.d(TAG, "Reintentando señalización en ${delayMs}ms (intento ${exponent + 1})")
        post {
            if (gen == generation && !stopped) onReconnectScheduled(exponent + 1, delayMs)
        }
        val runnable = Runnable {
            reconnectRunnable = null
            open(gen)
        }
        reconnectRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            handler.post(block)
        }
    }

    private companion object {
        const val TAG = "CamXSignaling"
    }
}
