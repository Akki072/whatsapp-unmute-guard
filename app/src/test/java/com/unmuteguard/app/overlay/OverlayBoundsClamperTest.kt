package com.unmuteguard.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayBoundsClamperTest {

    private val phoneBounds = SafeWindowBounds(
        left = 0,
        top = 120,
        right = 1080,
        bottom = 2280
    )

    @Test
    fun clampsNegativeAndCutoutOverlappingCoordinatesIntoSafeArea() {
        val clamped = OverlayBoundsClamper.clamp(
            x = -40,
            y = 10,
            viewWidth = 320,
            viewHeight = 110,
            safeBounds = phoneBounds,
            marginPx = 16
        )

        assertEquals(OverlayPoint(x = 16, y = 136), clamped)
    }

    @Test
    fun clampsOffScreenPositionAfterFoldableOrRotationResize() {
        val compactBounds = SafeWindowBounds(left = 0, top = 80, right = 800, bottom = 900)
        val clamped = OverlayBoundsClamper.clamp(
            x = 1600,
            y = 2000,
            viewWidth = 300,
            viewHeight = 100,
            safeBounds = compactBounds,
            marginPx = 12
        )

        assertEquals(OverlayPoint(x = 488, y = 788), clamped)
    }

    @Test
    fun preservesValidCoordinateWithinSafeBounds() {
        val clamped = OverlayBoundsClamper.clamp(
            x = 240,
            y = 500,
            viewWidth = 300,
            viewHeight = 100,
            safeBounds = phoneBounds,
            marginPx = 16
        )

        assertEquals(OverlayPoint(x = 240, y = 500), clamped)
    }
}
