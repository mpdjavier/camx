package com.camx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcSettingsTest {

    @Test
    fun normalizeHostHandlesLocalIpAndRemoteUrls() {
        assertEquals("192.168.1.50", normalizeHost(" 192.168.1.50 "))
        assertEquals("192.168.1.50", normalizeHost("http://192.168.1.50:8080/"))
        assertEquals("10.0.2.2", normalizeHost("10.0.2.2:8080"))
        assertEquals("https://abc.trycloudflare.com", normalizeHost("https://abc.trycloudflare.com/"))
        assertEquals("https://abc.trycloudflare.com", normalizeHost("wss://abc.trycloudflare.com/"))
        assertEquals("https://camx.example.com/sub", normalizeHost("https://camx.example.com/sub/"))
        assertEquals("", normalizeHost("   "))
    }

    @Test
    fun toSignalingHttpUrlBuildsLocalAndTlsUrls() {
        val local = PcSettings(host = "192.168.1.50", port = 8080, token = "tok123")
        assertFalse(local.usesFullUrl)
        assertEquals(
            "http://192.168.1.50:8080/ws?role=publisher&token=tok123",
            local.toSignalingHttpUrl()?.toString(),
        )

        val remote = PcSettings(host = "https://abc.trycloudflare.com", port = 443, token = "tok456")
        assertTrue(remote.usesFullUrl)
        assertTrue(remote.isConfigured)
        assertEquals(
            "https://abc.trycloudflare.com/ws?role=publisher&token=tok456",
            remote.toSignalingHttpUrl()?.toString(),
        )

        val withPath = PcSettings(host = "https://camx.example.com/cam", port = 443, token = "t1")
        assertEquals(
            "https://camx.example.com/cam/ws?role=publisher&token=t1",
            withPath.toSignalingHttpUrl()?.toString(),
        )

        assertEquals(
            "ws://192.168.1.50:8080/ws?role=publisher",
            local.signalingDisplayUrl(),
        )
        assertEquals(
            "wss://abc.trycloudflare.com/ws?role=publisher",
            remote.signalingDisplayUrl(),
        )
        assertFalse(local.signalingDisplayUrl().contains("tok123"))
        assertFalse(remote.signalingDisplayUrl().contains("tok456"))
    }

    @Test
    fun parseQrPayloadParsesLocalAndRemotePayloads() {
        val local = parseQrPayload("""{"v":1,"url":"http://192.168.100.59:8080","token":"abc123"}""")
        assertNotNull(local)
        assertEquals("192.168.100.59", local!!.host)
        assertEquals(8080, local.port)
        assertEquals("abc123", local.token)
        assertFalse(local.usesFullUrl)

        val remote = parseQrPayload("""{"v":1,"url":"https://my-tunnel.trycloudflare.com","token":"xyz789"}""")
        assertNotNull(remote)
        assertEquals("https://my-tunnel.trycloudflare.com", remote!!.host)
        assertEquals(443, remote.port)
        assertEquals("xyz789", remote.token)
        assertTrue(remote.usesFullUrl)

        assertNull(parseQrPayload("not json"))
        assertNull(parseQrPayload("""{"url":"https://only-url.com"}"""))
        assertNull(parseQrPayload("""{"url":"ftp://invalid","token":"x"}"""))
    }
}
