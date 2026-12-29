package com.camx.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

data class PcSettings(
    val host: String = "",
    val port: Int = 8080,
    val token: String = "",
) {
    val usesFullUrl: Boolean
        get() = host.startsWith("http://", ignoreCase = true) ||
            host.startsWith("https://", ignoreCase = true)

    val isConfigured: Boolean
        get() = host.isNotBlank() && token.isNotBlank() && (usesFullUrl || port in 1..65535)

    val displayEndpoint: String
        get() = if (usesFullUrl) host else "$host:$port"

    /**
     * Construye la URL HTTP/HTTPS para que OkHttp haga upgrade a WebSocket (ws/wss).
     * Soporta tanto IP+puerto en red local como URLs HTTPS de túneles (cloudflared, ngrok, etc.).
     */
    fun toSignalingHttpUrl(): HttpUrl? {
        if (!isConfigured) return null
        return try {
            val baseBuilder = if (usesFullUrl) {
                val parsed = host.toHttpUrlOrNull() ?: return null
                parsed.newBuilder()
            } else {
                HttpUrl.Builder()
                    .scheme("http")
                    .host(host)
                    .port(port)
            }
            baseBuilder
                .addPathSegment("ws")
                .addQueryParameter("role", "publisher")
                .addQueryParameter("token", token)
                .build()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Endpoint de señalización sin el token, apto para mostrar en diagnóstico. */
    fun signalingDisplayUrl(): String {
        val url = toSignalingHttpUrl() ?: return ""
        return url.newBuilder()
            .removeAllQueryParameters("token")
            .build()
            .toString()
            .replaceFirst("http://", "ws://")
            .replaceFirst("https://", "wss://")
    }
}

/**
 * Normaliza la entrada del usuario:
 * - Si empieza con https:// o wss://, la conserva como URL completa https://... (túnel remoto).
 * - Si empieza con http:// o ws:// y tiene path o puerto explícito, la normaliza; si es solo http://ip/, deja el host.
 * - Si es solo IP o hostname (ej. "192.168.1.50" o "10.0.2.2"), deja el host limpio.
 */
fun normalizeHost(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""

    val lower = trimmed.lowercase()
    if (lower.startsWith("https://") || lower.startsWith("wss://")) {
        val asHttps = if (lower.startsWith("wss://")) "https://${trimmed.substring(6)}" else trimmed
        val parsed = asHttps.toHttpUrlOrNull()
        return if (parsed != null) {
            val clean = parsed.toString().trimEnd('/')
            clean
        } else {
            asHttps.trimEnd('/')
        }
    }

    if (lower.startsWith("http://") || lower.startsWith("ws://")) {
        val asHttp = if (lower.startsWith("ws://")) "http://${trimmed.substring(5)}" else trimmed
        val parsed = asHttp.toHttpUrlOrNull()
        if (parsed != null) {
            val hasCustomPath = parsed.encodedPath.isNotEmpty() && parsed.encodedPath != "/"
            if (hasCustomPath) return parsed.toString().trimEnd('/')
            return parsed.host
        }
    }

    var value = trimmed
        .removePrefix("http://")
        .removePrefix("https://")
        .removePrefix("ws://")
        .removePrefix("wss://")
        .substringBefore('/')
    if (value.count { it == ':' } == 1) {
        val hostPart = value.substringBefore(':')
        val portPart = value.substringAfter(':')
        if (portPart.toIntOrNull() != null) value = hostPart
    }
    return value.trim()
}

/**
 * Parsea el payload del QR generado por CamX PC:
 *   {"v":1,"url":"http://192.168.1.50:8080","token":"..."}
 *   {"v":1,"url":"https://xxxx.trycloudflare.com","token":"..."}
 */
fun parseQrPayload(raw: String): PcSettings? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val json = try {
        JSONObject(trimmed)
    } catch (_: Throwable) {
        return null
    }
    val urlText = json.optString("url", "").trim()
    val token = json.optString("token", "").trim()
    if (urlText.isEmpty() || token.isEmpty()) return null

    val normalized = urlText
        .replace(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
        .replace(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
    val parsed = normalized.toHttpUrlOrNull() ?: return null

    return if (parsed.isHttps) {
        PcSettings(
            host = parsed.toString().trimEnd('/'),
            port = parsed.port,
            token = token,
        )
    } else {
        val hasCustomPath = parsed.encodedPath.isNotEmpty() && parsed.encodedPath != "/"
        PcSettings(
            host = if (hasCustomPath) parsed.toString().trimEnd('/') else parsed.host,
            port = parsed.port,
            token = token,
        )
    }
}

class SettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext
        .getSharedPreferences("camx_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<PcSettings> = _settings.asStateFlow()

    private val _recordingTreeUri = MutableStateFlow(prefs.getString(KEY_RECORDING_TREE_URI, null)?.takeIf { it.isNotBlank() })
    val recordingTreeUri: StateFlow<String?> = _recordingTreeUri.asStateFlow()

    /** Visor local de cámara dentro de la app: desactivado por defecto. */
    private val _localViewerEnabled = MutableStateFlow(prefs.getBoolean(KEY_LOCAL_VIEWER_ENABLED, false))
    val localViewerEnabled: StateFlow<Boolean> = _localViewerEnabled.asStateFlow()

    fun save(settings: PcSettings) {
        val cleanHost = normalizeHost(settings.host)
        val clean = settings.copy(
            host = cleanHost,
            port = settings.port.coerceIn(1, 65535),
            token = settings.token.trim(),
        )
        _settings.value = clean
        prefs.edit()
            .putString(KEY_HOST, clean.host)
            .putInt(KEY_PORT, clean.port)
            .putString(KEY_TOKEN, clean.token)
            .apply()
    }

    fun setRecordingTreeUri(uriString: String?) {
        val clean = uriString?.trim()?.takeIf { it.isNotEmpty() }
        _recordingTreeUri.value = clean
        prefs.edit().apply {
            if (clean == null) remove(KEY_RECORDING_TREE_URI)
            else putString(KEY_RECORDING_TREE_URI, clean)
        }.apply()
    }

    fun setLocalViewerEnabled(enabled: Boolean) {
        _localViewerEnabled.value = enabled
        prefs.edit().putBoolean(KEY_LOCAL_VIEWER_ENABLED, enabled).apply()
    }

    private fun load(): PcSettings {
        val host = prefs.getString(KEY_HOST, "").orEmpty().trim()
        val port = prefs.getInt(KEY_PORT, 8080).let { if (it in 1..65535) it else 8080 }
        val token = prefs.getString(KEY_TOKEN, "").orEmpty().trim()
        return PcSettings(host = host, port = port, token = token)
    }

    private companion object {
        const val KEY_HOST = "pc_host"
        const val KEY_PORT = "pc_port"
        const val KEY_TOKEN = "pc_token"
        const val KEY_RECORDING_TREE_URI = "recording_tree_uri"
        const val KEY_LOCAL_VIEWER_ENABLED = "local_viewer_enabled"
    }
}
