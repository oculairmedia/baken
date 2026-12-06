package com.letta.mobile.ui.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import com.letta.mobile.data.chat.display.ChatFontScale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatFontScaleGestureTest {
    private val zoomRegions = WheelZoomRegions()

    @Test
    fun tinyPinchStepsAccumulateAndStayWithinFontScaleLimits() {
        val first = gestureEvent(PointerEventType.ScaleChange, scale = 1.003f)
        val second = gestureEvent(PointerEventType.ScaleChange, scale = 1.003f)
        val large = gestureEvent(PointerEventType.ScaleChange, scale = 4f)

        val firstScale = assertNotNull(consumeChatFontZoom(first, 1f, zoomRegions))
        assertEquals(1f, ChatFontScale.snap(firstScale))
        val secondScale = assertNotNull(consumeChatFontZoom(second, firstScale, zoomRegions))
        assertEquals(1.01f, ChatFontScale.snap(secondScale))
        assertEquals(ChatFontScale.MAX, consumeChatFontZoom(large, secondScale, zoomRegions))
        assertTrue(first.changes.single().isConsumed)
    }

    @Test
    fun ctrlWheelStillScalesWhilePlainWheelAndPanPassThrough() {
        val wheel = gestureEvent(PointerEventType.Scroll, scroll = Offset(0f, -1f))
        val ctrlWheel = gestureEvent(
            PointerEventType.Scroll, scroll = Offset(0f, -1f),
            modifiers = PointerKeyboardModifiers(isCtrlPressed = true),
        )
        val pan = gestureEvent(PointerEventType.PanMove, pan = Offset(3f, 15f))

        assertNull(consumeChatFontZoom(wheel, 1f, zoomRegions))
        assertNull(consumeChatFontZoom(pan, 1f, zoomRegions))
        assertFalse(wheel.changes.single().isConsumed)
        assertFalse(pan.changes.single().isConsumed)
        assertEquals(1.1f, consumeChatFontZoom(ctrlWheel, 1f, zoomRegions))
        assertTrue(ctrlWheel.changes.single().isConsumed)
    }

    @Test
    fun localZoomSurfacesKeepTheirOwnPinches() {
        val handled = gestureEvent(PointerEventType.ScaleChange, scale = 1.25f)
        handled.changes.single().consume()
        assertNull(consumeChatFontZoom(handled, 1f, zoomRegions))

        zoomRegions.register { Rect(0f, 0f, 80f, 80f) }
        val insideBoard = gestureEvent(PointerEventType.ScaleChange, scale = 1.25f)
        assertNull(consumeChatFontZoom(insideBoard, 1f, zoomRegions))
        assertFalse(insideBoard.changes.single().isConsumed)
    }
}
