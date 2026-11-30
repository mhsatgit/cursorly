package com.cursorly.trackpad

import com.cursorly.trackpad.input.LocalHidGestureEngine
import com.cursorly.trackpad.model.TrackpadOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalHidGestureEngineTest {

    @Test
    fun oneFingerMoveProducesMouseDeltasAndRotatesInLandscape() {
        val engine = LocalHidGestureEngine()
        engine.sensitivity = 1.0f

        engine.onTouchDown(0, 0f, 0f, 1.000)
        val portraitActions = engine.onTouchMove(0, 25f, 0f, 1.016)
        assertTrue(portraitActions.any { it.dx > 0 && it.dy == 0 })
        engine.onTouchUp(0, 25f, 0f, 1.032)

        engine.reset()
        engine.orientation = TrackpadOrientation.LANDSCAPE
        engine.onTouchDown(0, 0f, 0f, 2.000)
        // Landscape rotates (dx, dy) -> (dy, -dx)
        val landscapeActions = engine.onTouchMove(0, 25f, 0f, 2.016)
        assertTrue(landscapeActions.any { it.dx == 0 && it.dy < 0 })
    }

    @Test
    fun singleTapDeferredClickAndDoubleTapDrag() {
        val engine = LocalHidGestureEngine()

        // Single tap -> deferred click fires once window expires
        engine.onTouchDown(0, 10f, 10f, 1.00)
        val immediate = engine.onTouchUp(0, 10f, 10f, 1.05)
        assertTrue(immediate.isEmpty())
        val deferred = engine.pollPendingActions(timestampSec = 1.30)
        assertEquals(2, deferred.size)
        assertEquals(0x01, deferred[0].buttons)
        assertEquals(0x00, deferred[1].buttons)

        // Double tap and move -> enters drag mode (buttons = 0x01) until lift
        engine.reset()
        engine.onTouchDown(0, 10f, 10f, 2.00)
        engine.onTouchUp(0, 10f, 10f, 2.05)
        engine.onTouchDown(0, 11f, 11f, 2.12)
        val dragActions = engine.onTouchMove(0, 35f, 11f, 2.15)
        assertTrue(dragActions.isNotEmpty())
        assertTrue(dragActions.all { (it.buttons and 0x01) != 0 })
        val releaseActions = engine.onTouchUp(0, 35f, 11f, 2.20)
        assertEquals(listOf(0x00), releaseActions.map { it.buttons })
    }

    @Test
    fun twoFingerScrollAndExplicitButtonPreservation() {
        val engine = LocalHidGestureEngine()

        engine.onTouchDown(0, 0f, 0f, 1.00)
        engine.onTouchDown(1, 30f, 0f, 1.00)
        val scrollActions = engine.onTouchMove(0, 0f, 40f, 1.02)
        assertTrue(scrollActions.any { it.wheelV > 0 })

        engine.reset()
        engine.naturalScroll = true
        engine.onTouchDown(0, 0f, 0f, 2.00)
        engine.onTouchDown(1, 30f, 0f, 2.00)
        val naturalActions = engine.onTouchMove(0, 0f, 40f, 2.02)
        assertTrue(naturalActions.any { it.wheelV < 0 })

        engine.reset()
        val down = engine.setExplicitButton(0x01, true)
        assertEquals(0x01, down.buttons)
        val rightClickWhileLeftHeld = engine.clickButton(0x02)
        assertEquals(listOf(0x03, 0x01), rightClickWhileLeftHeld.map { it.buttons })
    }
}
