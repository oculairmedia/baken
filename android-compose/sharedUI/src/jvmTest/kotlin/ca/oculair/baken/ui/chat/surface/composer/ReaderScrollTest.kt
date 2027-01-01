package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.ui.input.pointer.PointerEventType
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReaderScrollTest {
    @Test
    fun onlyVerticalMotionInTheMatchingEventCounts() {
        assertTrue(isReaderMovement(PointerEventType.Scroll, 1f, 0f))
        assertTrue(isReaderMovement(PointerEventType.PanMove, 0f, -0.25f))
        assertFalse(isReaderMovement(PointerEventType.Scroll, 0f, 1f))
        assertFalse(isReaderMovement(PointerEventType.PanMove, 1f, 0f))
        assertFalse(isReaderMovement(PointerEventType.Move, 1f, 1f))
        assertFalse(isReaderMovement(PointerEventType.ScaleChange, 1f, 1f))
        assertFalse(isReaderMovement(PointerEventType.PanMove, 0f, 1f, zoom = true))
        assertFalse(isReaderMovement(PointerEventType.Scroll, 1f, 0f, zoom = true))
    }
}
