package ca.oculair.baken.ui.canvas.boards

import ca.oculair.baken.data.canvas.mount.client.ConversationCanvasPicker
import ca.oculair.baken.ui.canvas.mount.CloseCanvasPaneShownOnBoard
import ca.oculair.baken.ui.canvas.mount.ProvideConversationCanvasPicker
import ca.oculair.baken.ui.shell.sidebar.ShellCanvasPane

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.library.CanvasBoardSessions
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.ui.canvas.ProvideCanvasHost
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry

/**
 * Opens a stored board by its id, for a view that shows one board wherever it is placed (a canvas
 * module in a shell lane). The source decides which store the id is read from.
 */
internal fun interface CanvasBoardSource {
    /**
     * A session over the stored board [canvasId], or null when there is no such board. The view
     * holds it until it gives it back with [release].
     */
    suspend fun open(canvasId: CanvasId): CanvasSession?

    /** Gives back a session [open] handed out, once the view no longer shows it. */
    fun release(session: CanvasSession) {}
}

/**
 * Where a view that shows a board by id opens it. Null (the default) is a host that cannot open
 * boards by id; such a view shows only boards already live in the host's
 * [ca.oculair.baken.ui.canvas.LocalCanvasSessionRegistry].
 */
internal val LocalCanvasBoardSource = staticCompositionLocalOf<CanvasBoardSource?> { null }

/** The window's board owner, including serialized host-specific session creation. */
val LocalCanvasBoardSessions = staticCompositionLocalOf<CanvasBoardSessions?> { null }

/** Retained page-key namespace belonging to the host's current board table. */
val LocalCanvasBoardGeneration = staticCompositionLocalOf { 0L }

/** A source opening boards through the window's [sessions], one live session per board. */
internal fun canvasBoardSource(sessions: CanvasBoardSessions): CanvasBoardSource = object : CanvasBoardSource {
    override suspend fun open(canvasId: CanvasId): CanvasSession? = sessions.acquire(canvasId)

    override fun release(session: CanvasSession) = sessions.release(session)
}

/**
 * Lets every view inside [content] open boards by id through the window's [sessions]; a host
 * passes the table it owns (see [CanvasBoardSessions] for who keeps a session alive and how long).
 */
@Composable
internal fun ProvideCanvasBoardSource(sessions: CanvasBoardSessions, content: @Composable () -> Unit) {
    val source = remember(sessions) { canvasBoardSource(sessions) }
    CompositionLocalProvider(LocalCanvasBoardSource provides source, content = content)
}

/**
 * A host's canvas services ([ProvideCanvasHost]: its live boards and views) together with the
 * window's table [boards], where every view inside [content] opens boards by id, and the window's
 * [picker] (which board each conversation shows; null is a host without canvas mounts). A host with
 * a side [pane] of canvases has it closed when the conversation on screen enters canvas mode with
 * the pane's board mounted: the board behind the chat shows it, so the pane copy closes.
 */
@Composable
fun ProvideCanvasHostWithBoards(
    viewers: CanvasDocumentViewerRegistry?,
    boards: CanvasBoardSessions,
    picker: ConversationCanvasPicker? = null,
    pane: ShellCanvasPane? = null,
    content: @Composable () -> Unit,
) {
    ProvideCanvasHost(boards.registry, viewers) {
        CompositionLocalProvider(LocalCanvasBoardSessions provides boards) {
            ProvideConversationCanvasPicker(picker) {
                if (pane != null) CloseCanvasPaneShownOnBoard(pane)
                ProvideCanvasBoardSource(boards, content)
            }
        }
    }
}
