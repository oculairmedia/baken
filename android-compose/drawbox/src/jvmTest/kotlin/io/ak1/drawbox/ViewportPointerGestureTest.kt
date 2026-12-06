package io.ak1.drawbox

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.testinput.gestureEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ViewportPointerGestureTest {
    @Test
    fun nativePanUsesPixelsAndMatchesWheelDirection() {
        val native = gestureEvent(PointerEventType.PanMove, pan = Offset(10f, -20f))
        val wheel = gestureEvent(PointerEventType.Scroll, scroll = Offset(1f, -2f))

        assertEquals(Intent.PanBy(Offset(-10f, 20f)), viewportPointerIntent(native))
        assertEquals(Intent.PanBy(Offset(-50f, 100f)), viewportPointerIntent(wheel))
    }

    @Test
    fun wheelModifiersKeepTheirExistingZoomAndHorizontalPan() {
        val anchor = Offset(24f, 51f)
        val ctrl = gestureEvent(
            PointerEventType.Scroll, position = anchor, scroll = Offset(0f, -1f),
            modifiers = PointerKeyboardModifiers(isCtrlPressed = true),
        )
        val shift = gestureEvent(
            PointerEventType.Scroll, scroll = Offset(0f, 1f),
            modifiers = PointerKeyboardModifiers(isShiftPressed = true),
        )

        assertEquals(Intent.ZoomBy(1.1f, anchor), viewportPointerIntent(ctrl))
        assertEquals(Intent.PanBy(Offset(-50f, 0f)), viewportPointerIntent(shift))
    }

    @Test
    fun nativePinchUsesItsAnchorAndSkipsAnAlreadyHandledEvent() {
        val anchor = Offset(24f, 51f)
        val pinch = gestureEvent(PointerEventType.ScaleChange, position = anchor, scale = 1.25f)
        val neutral = gestureEvent(PointerEventType.ScaleChange)

        assertEquals(Intent.ZoomBy(1.25f, anchor), viewportPointerIntent(pinch))
        assertNull(viewportPointerIntent(neutral))
        pinch.changes.single().consume()
        assertNull(viewportPointerIntent(pinch))
    }
}
