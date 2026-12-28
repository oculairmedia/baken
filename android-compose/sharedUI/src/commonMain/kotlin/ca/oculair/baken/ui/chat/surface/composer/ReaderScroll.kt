package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
                val zooms = event.keyboardModifiers.isCtrlPressed || event.keyboardModifiers.isMetaPressed
                val moves = event.changes.any { it.scrollDelta.y != 0f }
                if (event.type == PointerEventType.Scroll && moves && !zooms) handoff.readerScrolls.tryEmit(Unit)
            }
        }
    }
}
