package com.unmuteguard.app.overlay

/**
 * Pure-Kotlin coordinate clamper for the floating overlay pill.
 * Keeps the overlay safely inside visible bounds (avoiding status bars, nav bars, and camera
 * cutouts) across phones, foldables, tablets, rotation, and Android 17 multi-window resizing.
 */
data class SafeWindowBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

data class OverlayPoint(val x: Int, val y: Int)

object OverlayBoundsClamper {

    fun clamp(
        x: Int,
        y: Int,
        viewWidth: Int,
        viewHeight: Int,
        safeBounds: SafeWindowBounds,
        marginPx: Int = 0
    ): OverlayPoint {
        val minX = safeBounds.left + marginPx
        val maxX = (safeBounds.right - marginPx - viewWidth.coerceAtLeast(0)).coerceAtLeast(minX)

        val minY = safeBounds.top + marginPx
        val maxY = (safeBounds.bottom - marginPx - viewHeight.coerceAtLeast(0)).coerceAtLeast(minY)

        return OverlayPoint(
            x = x.coerceIn(minX, maxX),
            y = y.coerceIn(minY, maxY)
        )
    }
}
