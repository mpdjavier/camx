package com.camx.app

import java.util.Locale
import kotlin.math.abs

/**
 * Presets y pasos de zoom compartidos por la UI y el widget.
 * Funciones puras para poder probarlas sin Android.
 */
object ZoomLevels {

    private val STANDARD_PRESETS = listOf(1f, 2f, 3f, 5f, 8f)

    fun hasZoom(minZoom: Float, maxZoom: Float): Boolean = maxZoom - minZoom > 0.02f

    fun presets(minZoom: Float, maxZoom: Float): List<Float> {
        if (!hasZoom(minZoom, maxZoom)) return emptyList()
        val raw = buildList {
            if (minZoom <= 0.65f) add((minZoom * 10f).toInt() / 10f)
            for (p in STANDARD_PRESETS) {
                if (p >= minZoom - 0.01f && p <= maxZoom + 0.01f) {
                    add(p.coerceIn(minZoom, maxZoom))
                }
            }
            if (maxZoom > 1.05f && none { abs(it - maxZoom) <= 0.25f }) {
                add((maxZoom * 10f).toInt() / 10f)
            }
        }
        return raw.fold(mutableListOf<Float>()) { acc, value ->
            if (acc.none { abs(it - value) <= 0.05f }) acc.add(value)
            acc
        }
    }

    /**
     * Siguiente/anterior preset respecto a [current]; si [current] quedó entre presets
     * (p. ej. por el slider), salta al preset más cercano en esa dirección.
     * Devuelve null si no hay zoom ajustable o ya está en el extremo.
     */
    fun step(current: Float, minZoom: Float, maxZoom: Float, increase: Boolean): Float? {
        if (!hasZoom(minZoom, maxZoom)) return null
        val ratio = current.coerceIn(minZoom, maxZoom)
        val levels = presets(minZoom, maxZoom)
        val next = if (increase) {
            levels.firstOrNull { it > ratio + 0.05f }
                ?: if (ratio < maxZoom - 0.05f) maxZoom else null
        } else {
            levels.lastOrNull { it < ratio - 0.05f }
                ?: if (ratio > minZoom + 0.05f) minZoom else null
        }
        return next?.coerceIn(minZoom, maxZoom)
    }

    fun format(ratio: Float): String = String.format(Locale.US, "%.1f×", ratio)
}
