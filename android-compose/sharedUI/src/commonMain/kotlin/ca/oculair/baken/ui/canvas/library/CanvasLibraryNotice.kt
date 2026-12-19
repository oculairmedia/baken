package ca.oculair.baken.ui.canvas.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.canvas.library.CanvasLibraryController
import ca.oculair.baken.ui.host.Overlay
import ca.oculair.baken.ui.host.OverlayAction
import ca.oculair.baken.ui.host.OverlayPresentation
import ca.oculair.baken.ui.host.OverlayPriority
import ca.oculair.baken.ui.host.OverlayResponse
import ca.oculair.baken.ui.host.OverlayTone
import ca.oculair.baken.ui.host.OverlayWhile

/** Persistent window notice for library failures; retry reloads without repeating edits or creation. */
@Composable
fun CanvasLibraryNotice(controller: CanvasLibraryController) {
    val state by controller.state.collectAsState()
    var retryAttempt by remember(controller) { mutableIntStateOf(0) }
    val notice = state.error?.let { message ->
        Overlay.Banner(
            message = if (state.isLoading) "Retrying canvas storage…" else message,
            key = "canvas-library-storage",
            presentation = OverlayPresentation(priority = OverlayPriority.High, durationMillis = null, tone = OverlayTone.Error),
            response = if (state.isLoading) OverlayResponse.None else OverlayResponse(OverlayAction("Retry") {
                retryAttempt++
                controller.refresh()
            }),
        )
    }
    key(controller) { OverlayWhile(notice, key = "$retryAttempt:${state.error}:${state.isLoading}") }
}
