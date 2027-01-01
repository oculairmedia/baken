package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.pointerInput

/** Tells the chat bar that the person turns the wheel or moves two fingers over the messages; it consumes nothing. */
@Composable
internal fun Modifier.reportsReaderScroll(): Modifier {
    val handoff = LocalComposerFocusHandoff.current ?: return this
    return pointerInput(handoff) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.scrollsMessages()) handoff.readerScrolls.tryEmit(Unit)
            }
        }
    }
}

/** A vertical scroll; with Ctrl or Cmd held it zooms instead. */
private fun PointerEvent.scrollsMessages(): Boolean {
    val zoom = keyboardModifiers.isCtrlPressed || keyboardModifiers.isMetaPressed
    return changes.any { isReaderMovement(type, it.scrollDelta.y, it.panOffset.y, zoom) }
}

/** Tao sends precision trackpad movement as pan phases, including inertial movement. */
internal fun isReaderMovement(type: PointerEventType, wheelY: Float, panY: Float, zoom: Boolean = false): Boolean = !zoom && when (type) {
    PointerEventType.Scroll -> wheelY != 0f
    PointerEventType.PanMove -> panY != 0f
    else -> false
}
