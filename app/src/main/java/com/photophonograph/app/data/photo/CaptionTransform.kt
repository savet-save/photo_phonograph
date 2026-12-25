package com.photophonograph.app.data.photo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Fit a rotated subtitle into the available area without changing its stored, unrotated frame. */
internal data class CaptionTransform(
    val dx: Float, val dy: Float, val scale: Float, val width: Float, val height: Float,
) {
    companion object {
        fun fit(
            rotation: Float, left: Float, top: Float, width: Float, height: Float,
            areaWidth: Float, areaHeight: Float,
        ): CaptionTransform {
            if (rotation == 0f || width <= 0 || height <= 0 || areaWidth <= 0 || areaHeight <= 0) return CaptionTransform(0f, 0f, 1f, width, height)
            val angle = Math.toRadians(rotation.toDouble())
            val c = abs(cos(angle)).toFloat()
            val s = abs(sin(angle)).toFloat()
            val rotatedWidth = width * c + height * s
            val rotatedHeight = height * c + width * s
            val scale = minOf(1f, areaWidth / rotatedWidth, areaHeight / rotatedHeight)
            fun offset(center: Float, extent: Float, available: Float): Float {
                val half = minOf(available, extent * scale) / 2
                return center.coerceIn(half, available - half) - center
            }
            return CaptionTransform(
                offset(left + width / 2, rotatedWidth, areaWidth),
                offset(top + height / 2, rotatedHeight, areaHeight),
                scale, rotatedWidth * scale, rotatedHeight * scale,
            )
        }
    }
}
