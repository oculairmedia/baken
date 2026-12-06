package com.letta.mobile.ui.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import io.ak1.drawbox.testinput.gestureEvent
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
