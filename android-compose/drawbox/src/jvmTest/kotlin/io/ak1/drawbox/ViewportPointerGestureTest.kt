package io.ak1.drawbox

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import io.ak1.drawbox.domain.model.Intent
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

// Compose only exposes the changes-only constructor publicly on JVM.
@Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
private fun gestureEvent(
    type: PointerEventType,
    position: Offset = Offset(40f, 60f),
    scroll: Offset = Offset.Zero,
    pan: Offset = Offset.Zero,
    scale: Float = 1f,
    modifiers: PointerKeyboardModifiers = PointerKeyboardModifiers(),
): PointerEvent {
    val change = PointerInputChange(
        id = PointerId(0),
        uptimeMillis = 20L,
        position = position,
        pressed = false,
        pressure = 1f,
        previousUptimeMillis = 10L,
        previousPosition = position,
        previousPressed = false,
        isInitiallyConsumed = false,
        type = PointerType.Mouse,
        scrollDelta = scroll,
        scaleFactor = scale,
        panOffset = pan,
    )
    return PointerEvent(
        changes = listOf(change),
        buttons = PointerButtons(),
        keyboardModifiers = modifiers,
        type = type,
        nativeEvent = null,
        button = null,
    )
}
