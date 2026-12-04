package com.letta.mobile.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/** A mouse's side buttons: back and forward. */
internal enum class MouseNavigation { Back, Forward }

/**
 * The side button this event pressed, or null for any other event. Platforms that turn the side
 * buttons into something else before they reach Compose (Android makes back the system Back) answer null.
 */
internal expect fun PointerEvent.mouseNavigationPress(): MouseNavigation?

/**
 * Routes a mouse's back and forward buttons, pressed anywhere inside, to [onBack] and [onForward].
 * Watched in the Initial pass and consumed, so one press steps once however deeply it lands. Popups
 * and native overlays outside this layout do not see them.
 */
@Composable
fun Modifier.mouseNavigationButtons(onBack: () -> Unit, onForward: () -> Unit): Modifier {
    // Read through state so a new lambda each recomposition does not restart the watch.
    val back by rememberUpdatedState(onBack)
    val forward by rememberUpdatedState(onForward)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pressed = event.mouseNavigationPress() ?: continue
                event.changes.forEach { it.consume() }
                when (pressed) {
                    MouseNavigation.Back -> back()
                    MouseNavigation.Forward -> forward()
                }
            }
        }
    }
}
