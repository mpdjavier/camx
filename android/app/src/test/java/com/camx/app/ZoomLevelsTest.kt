package com.camx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomLevelsTest {

    @Test
    fun presetsIncludeSupportedStandardAndMaxValues() {
        assertEquals(listOf(1f, 2f, 3f, 5f, 8f), ZoomLevels.presets(1f, 8f))
        assertEquals(listOf(0.5f, 1f, 2f, 3f, 5f, 8f, 10f), ZoomLevels.presets(0.5f, 10f))
        assertEquals(listOf(1f, 2f, 3f, 4f), ZoomLevels.presets(1f, 4f))
        assertEquals(emptyList<Float>(), ZoomLevels.presets(1f, 1f))
        assertTrue(ZoomLevels.hasZoom(1f, 8f))
        assertFalse(ZoomLevels.hasZoom(1f, 1.01f))
    }

    @Test
    fun stepWalksThroughPresetsUpAndDown() {
        assertEquals(2f, ZoomLevels.step(1f, 1f, 10f, increase = true))
        assertEquals(3f, ZoomLevels.step(2f, 1f, 10f, increase = true))
        assertEquals(5f, ZoomLevels.step(3f, 1f, 10f, increase = true))
        assertEquals(8f, ZoomLevels.step(5f, 1f, 10f, increase = true))
        assertEquals(10f, ZoomLevels.step(8f, 1f, 10f, increase = true))
        assertNull(ZoomLevels.step(10f, 1f, 10f, increase = true))

        assertEquals(8f, ZoomLevels.step(10f, 1f, 10f, increase = false))
        assertEquals(5f, ZoomLevels.step(8f, 1f, 10f, increase = false))
        assertEquals(3f, ZoomLevels.step(5f, 1f, 10f, increase = false))
        assertEquals(2f, ZoomLevels.step(3f, 1f, 10f, increase = false))
        assertEquals(1f, ZoomLevels.step(2f, 1f, 10f, increase = false))
        assertNull(ZoomLevels.step(1f, 1f, 10f, increase = false))
    }

    @Test
    fun stepFromIntermediateSliderValueJumpsToNearestPreset() {
        assertEquals(2f, ZoomLevels.step(1.5f, 1f, 8f, increase = true))
        assertEquals(1f, ZoomLevels.step(1.5f, 1f, 8f, increase = false))
    }

    @Test
    fun stepReachesMaxZoomWhenNotExactPreset() {
        // 8.2 no se agrega como preset porque 8 ya está a menos de 0.25.
        assertEquals(listOf(1f, 2f, 3f, 5f, 8f), ZoomLevels.presets(1f, 8.2f))
        assertEquals(8.2f, ZoomLevels.step(8f, 1f, 8.2f, increase = true))
        assertNull(ZoomLevels.step(8.2f, 1f, 8.2f, increase = true))
        assertEquals(8f, ZoomLevels.step(8.2f, 1f, 8.2f, increase = false))
    }

    @Test
    fun stepReturnsNullWithoutAdjustableZoom() {
        assertNull(ZoomLevels.step(1f, 1f, 1f, increase = true))
        assertNull(ZoomLevels.step(1f, 1f, 1f, increase = false))
    }

    @Test
    fun formatUsesOneDecimalAndTimesSign() {
        assertEquals("1.0×", ZoomLevels.format(1f))
        assertEquals("2.5×", ZoomLevels.format(2.5f))
        assertEquals("10.0×", ZoomLevels.format(10f))
    }
}
