package ca.oculair.baken.desktop.canvas

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ca.oculair.baken.data.canvas.CanvasDocumentStore
import ca.oculair.baken.data.canvas.library.CanvasLibraryController
import kotlinx.coroutines.CoroutineScope

/** Desktop supplies storage and sync bindings; library state and failure policy are shared. */
@Composable
internal fun rememberDesktopCanvasLibrary(
    store: CanvasDocumentStore,
    scope: CoroutineScope,
): CanvasLibraryController = remember(store, scope) {
    CanvasLibraryController(
        store,
        scope,
        DesktopCanvasArchiveStore(),
        DesktopCanvasHostSync.options,
    )
}

/** The conversation list's archive filter, as it applies to the canvas library. */
internal fun ca.oculair.baken.desktop.chat.ConversationArchiveFilter.toCanvasArchiveFilter(): ca.oculair.baken.data.canvas.CanvasArchiveFilter =
    when (this) {
        ca.oculair.baken.desktop.chat.ConversationArchiveFilter.Active -> ca.oculair.baken.data.canvas.CanvasArchiveFilter.ACTIVE
        ca.oculair.baken.desktop.chat.ConversationArchiveFilter.Archived -> ca.oculair.baken.data.canvas.CanvasArchiveFilter.ARCHIVED
        ca.oculair.baken.desktop.chat.ConversationArchiveFilter.All -> ca.oculair.baken.data.canvas.CanvasArchiveFilter.ALL
    }
