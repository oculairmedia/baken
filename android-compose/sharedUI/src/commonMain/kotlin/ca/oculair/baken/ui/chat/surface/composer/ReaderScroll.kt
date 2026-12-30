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
    if (type != PointerEventType.Scroll) return false
    if (keyboardModifiers.isCtrlPressed || keyboardModifiers.isMetaPressed) return false
    return changes.any { it.scrollDelta.y != 0f }
}
