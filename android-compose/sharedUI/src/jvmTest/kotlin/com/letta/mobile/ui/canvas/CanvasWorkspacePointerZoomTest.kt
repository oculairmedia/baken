package com.letta.mobile.ui.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasWorkspacePointerZoomTest {
    private val controller = DrawBoxController(Reducer(UseCase()))

    @Test
    fun pinchZoomsAtThePointerAndConsumesOnlyOnce() {
        val anchor = Offset(40f, 60f)
        val pinch = gestureEvent(PointerEventType.ScaleChange, position = anchor, scale = 1.5f)
        val before = controller.state.value.viewport
        val worldAnchor = before.screenToWorld(anchor)

        assertTrue(CanvasWorkspaceSupport.handleWheelZoom(pinch, controller))
        val after = controller.state.value.viewport
        assertEquals(before.scale * 1.5f, after.scale)
        assertEquals(worldAnchor, after.screenToWorld(anchor))
        assertTrue(pinch.changes.single().isConsumed)
        assertFalse(CanvasWorkspaceSupport.handleWheelZoom(pinch, controller))
        assertEquals(after, controller.state.value.viewport)
    }

    @Test
    fun wheelStillRequiresCtrlOrMetaAndNativePanBelongsToDrawBox() {
        val plain = gestureEvent(PointerEventType.Scroll, scroll = Offset(0f, 1f))
        val pan = gestureEvent(PointerEventType.PanMove, pan = Offset(4f, 10f))
        val neutral = gestureEvent(PointerEventType.ScaleChange)
        val metaWheel = gestureEvent(
            PointerEventType.Scroll, scroll = Offset(0f, 1f),
            modifiers = PointerKeyboardModifiers(isMetaPressed = true),
        )

        for (event in listOf(plain, pan, neutral)) {
            assertFalse(CanvasWorkspaceSupport.handleWheelZoom(event, controller))
            assertFalse(event.changes.single().isConsumed)
        }
        assertTrue(CanvasWorkspaceSupport.handleWheelZoom(metaWheel, controller, zoomStep = 2f))
        assertEquals(0.5f, controller.state.value.viewport.scale)
    }
}

// Compose only exposes the changes-only constructor publicly on JVM.
@Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
internal fun gestureEvent(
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
