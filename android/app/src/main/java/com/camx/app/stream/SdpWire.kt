package com.camx.app.stream

import org.json.JSONObject

/**
 * Normaliza un SDP remoto antes de pasarlo a WebRTC.
 *
 * El parser nativo (`api/webrtc_sdp.cc`, `GetLine`) exige que TODAS las líneas
 * terminen en '\n', incluida la última. Recortar el SDP con `.trim()` elimina
 * el salto final y provoca `Invalid SDP line.`: `CreateSessionDescription`
 * devuelve null y JNI falla con `SessionDescription is NULL.`.
 *
 * Devuelve null si el texto no es un SDP utilizable (vacío, `"null"`, no
 * empieza por `v=0` o no tiene ninguna sección `m=`).
 */
internal fun normalizeRemoteSdpForWebRtc(raw: String): String? {
    val sdp = raw.removePrefix("\uFEFF")
    if (sdp.isBlank() || !sdp.startsWith("v=0")) return null
    if (!sdp.contains("\nm=")) return null
    if (sdp.endsWith("\n")) return sdp
    val lineBreak = if (sdp.contains("\r\n")) "\r\n" else "\n"
    return sdp.trimEnd('\r', '\n') + lineBreak
}

/**
 * Lee un SDP de un JSON sin recortarlo y sin confundir el valor JSON `null`
 * con el texto `"null"` (Android `optString` devuelve "null" en ese caso).
 */
internal fun jsonSdpOrNull(json: JSONObject, key: String = "sdp"): String? {
    if (!json.has(key) || json.isNull(key)) return null
    val value = json.optString(key, "")
    return value.ifBlank { null }
}
