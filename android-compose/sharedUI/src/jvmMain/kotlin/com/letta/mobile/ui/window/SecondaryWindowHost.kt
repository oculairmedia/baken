package com.letta.mobile.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize

/** A secondary desktop window: its [title], its [size], and whether it is a [popOut]. */
@Immutable
data class SecondaryWindowSpec(
    val title: String,
    val size: DpSize,
    /** Undecorated, not resizable and sized to its content: the window draws its own title bar. */
    val popOut: Boolean = false,
)

/**
 * Opens secondary windows (pop-out alerts, dev tools) for desktop UI that cannot name the host's
 * window toolkit. The desktop provides one through [LocalSecondaryWindowHost]; where none is
 * provided (tests, previews), callers fall back to drawing inside the current window.
 */
@Stable
interface SecondaryWindowHost {
    /**
     * A window showing [content] until [onCloseRequest] removes it from the composition. [content]
     * gets the modifier that drags the window by the area it is applied to (a pop-out has no
     * native title bar to drag).
     */
    @Composable
    fun Window(spec: SecondaryWindowSpec, onCloseRequest: () -> Unit, content: @Composable (dragArea: Modifier) -> Unit)
}

/** The window's secondary-window host, or null when this composition cannot open windows. */
val LocalSecondaryWindowHost = staticCompositionLocalOf<SecondaryWindowHost?> { null }
