package com.letta.mobile.ui.memory

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import com.letta.mobile.data.memory.graph.MemoryGraphPoint
import com.letta.mobile.data.memory.graph.MemoryGraphZoomLimits
import com.letta.mobile.ui.canvas.gestureEvent
import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemoryGraphPointerGestureTest {
    private val state = MemoryGraphViewportState(MemoryGraphZoomLimits(0.15f, 4f, 1f), 0f, 0f)

    @Test
    fun nativePanMovesBothAxesWithoutZoom() {
        val pan = gestureEvent(PointerEventType.PanMove, pan = Offset(8f, -16f))

        state.handleGraphViewportGesture(pan)

        assertEquals(-8f, state.viewport.offsetX)
        assertEquals(16f, state.viewport.offsetY)
        assertEquals(1f, state.viewport.scale)
        assertTrue(pan.changes.single().isConsumed)
    }

    @Test
    fun nativePinchAndWheelZoomAboutThePointer() {
        val pointer = Offset(40f, 60f)
        val focus = MemoryGraphPoint(pointer.x, pointer.y)
        val pinch = gestureEvent(PointerEventType.ScaleChange, position = pointer, scale = 2f)
        val wheel = gestureEvent(PointerEventType.Scroll, position = pointer, scroll = Offset(0f, 1f))

        state.handleGraphViewportGesture(pinch)
        assertEquals(2f, state.viewport.scale)
        assertEquals(focus, state.viewport.toLayout(focus))
        assertTrue(pinch.changes.single().isConsumed)

        state.handleGraphViewportGesture(wheel)
        assertEquals(2f * exp(-0.12f), state.viewport.scale, 0.00001f)
        assertEquals(focus.x, state.viewport.toLayout(focus).x, 0.00001f)
        assertEquals(focus.y, state.viewport.toLayout(focus).y, 0.00001f)
        assertTrue(wheel.changes.single().isConsumed)
    }

    @Test
    fun invalidPinchesLeaveViewportAndPointerUntouched() {
        for (factor in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val pinch = gestureEvent(PointerEventType.ScaleChange, scale = factor)
            state.handleGraphViewportGesture(pinch)
            assertEquals(1f, state.viewport.scale)
            assertFalse(pinch.changes.single().isConsumed)
        }
    }

    @Test
    fun neutralOrAlreadyConsumedPinchesDoNotMoveTheGraph() {
        val neutral = gestureEvent(PointerEventType.ScaleChange)
        val consumed = gestureEvent(PointerEventType.ScaleChange, scale = 2f)
        consumed.changes.single().consume()

        state.handleGraphViewportGesture(neutral)
        state.handleGraphViewportGesture(consumed)

        assertEquals(1f, state.viewport.scale)
        assertFalse(neutral.changes.single().isConsumed)
    }
}
