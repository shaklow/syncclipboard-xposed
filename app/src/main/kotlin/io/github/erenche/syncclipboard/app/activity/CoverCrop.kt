package io.github.erenche.syncclipboard.app.activity

import kotlin.math.roundToInt

/** Positions are fractions of the available travel, independent of the preview resolution. */
internal data class CoverCrop(val zoom: Float = 1f, val x: Float = .5f, val y: Float = .5f) {
    private fun span(sourceAspect: Float, frameAspect: Float): Pair<Float, Float> {
        val width = minOf(1f, frameAspect / sourceAspect) / zoom
        val height = minOf(1f, sourceAspect / frameAspect) / zoom
        return width to height
    }

    fun region(width: Int, height: Int, aspect: Float): CropRegion {
        val (w, h) = span(width.toFloat() / height, aspect)
        val pixelsX = (width * w).roundToInt().coerceIn(1, width)
        val pixelsY = (height * h).roundToInt().coerceIn(1, height)
        return CropRegion(((width - pixelsX) * x).roundToInt(), ((height - pixelsY) * y).roundToInt(), pixelsX, pixelsY)
    }

    /** Keep the source point under the fingers fixed during a pinch. */
    fun transform(
        sourceAspect: Float, frameAspect: Float, factor: Float,
        focusX: Float = .5f, focusY: Float = .5f, dx: Float = 0f, dy: Float = 0f
    ): CoverCrop {
        val next = copy(zoom = (zoom * factor).coerceIn(1f, MAX_ZOOM))
        val (w, h) = span(sourceAspect, frameAspect)
        val (newW, newH) = next.span(sourceAspect, frameAspect)
        fun move(start: Float, old: Float, new: Float, pivot: Float, pan: Float): Float {
            if (new >= 1f) return .5f
            val left = start * (1f - old) + pivot * (old - new) - pan * new
            return (left / (1f - new)).coerceIn(0f, 1f)
        }
        return next.copy(x = move(x, w, newW, focusX, dx), y = move(y, h, newH, focusY, dy))
    }

    companion object { const val MAX_ZOOM = 5f }
}

internal data class CropRegion(val left: Int, val top: Int, val width: Int, val height: Int)
