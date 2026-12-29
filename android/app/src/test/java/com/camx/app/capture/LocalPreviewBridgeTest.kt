package com.camx.app.capture

import androidx.camera.core.Preview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPreviewBridgeTest {

    private fun provider(): Preview.SurfaceProvider {
        // Captura una referencia para que cada llamada cree una instancia distinta.
        val token = Any()
        return Preview.SurfaceProvider { token.hashCode() }
    }

    @Test
    fun startsDisabledWithoutProviderOrError() {
        val bridge = LocalPreviewBridge()
        assertNull(bridge.currentSurfaceProvider())
        assertNull(bridge.previewError.value)
    }

    @Test
    fun setProviderNotifiesListenersAndClearsError() {
        val bridge = LocalPreviewBridge()
        bridge.reportError("error previo")
        val provider = provider()
        val received = mutableListOf<Preview.SurfaceProvider?>()
        val listener: (Preview.SurfaceProvider?) -> Unit = { received.add(it) }
        bridge.addListener(listener)

        bridge.setSurfaceProvider(provider)

        assertSame(provider, bridge.currentSurfaceProvider())
        assertNull(bridge.previewError.value)
        assertEquals(1, received.size)
        assertSame(provider, received.single())
    }

    @Test
    fun settingSameProviderDoesNotNotifyAgain() {
        val bridge = LocalPreviewBridge()
        val provider = provider()
        var calls = 0
        bridge.addListener { calls++ }

        bridge.setSurfaceProvider(provider)
        bridge.setSurfaceProvider(provider)

        assertEquals(1, calls)
    }

    @Test
    fun clearOnlyRemovesMatchingProvider() {
        val bridge = LocalPreviewBridge()
        val provider = provider()
        val other = provider()
        val received = mutableListOf<Preview.SurfaceProvider?>()
        bridge.addListener { received.add(it) }
        bridge.setSurfaceProvider(provider)

        bridge.clearSurfaceProvider(other)
        assertSame(provider, bridge.currentSurfaceProvider())
        assertEquals(1, received.size)

        bridge.clearSurfaceProvider(provider)
        assertNull(bridge.currentSurfaceProvider())
        assertEquals(listOf<Preview.SurfaceProvider?>(provider, null), received)
    }

    @Test
    fun removedListenerReceivesNoFurtherEvents() {
        val bridge = LocalPreviewBridge()
        var calls = 0
        val listener: (Preview.SurfaceProvider?) -> Unit = { calls++ }
        bridge.addListener(listener)
        bridge.removeListener(listener)

        bridge.setSurfaceProvider(provider())

        assertEquals(0, calls)
    }

    @Test
    fun reportErrorCanSetAndClear() {
        val bridge = LocalPreviewBridge()
        bridge.reportError("No se pudo iniciar el visor")
        assertEquals("No se pudo iniciar el visor", bridge.previewError.value)

        bridge.reportError(null)
        assertTrue(bridge.previewError.value == null)
    }
}
