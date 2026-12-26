package ca.oculair.baken.ui.canvas

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.canvas.CanvasSessionRegistry
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry
import ca.oculair.baken.ui.canvas.plugin.LocalCanvasDocumentViewerRegistry

/**
 * The host's live boards, which its canvas_* tools edit in place. A host that serves those tools
 * provides its registry once at its root, so every [CanvasWorkspace] it mounts registers there;
 * null (the default) is a host whose canvas_* are answered elsewhere, as web's and Android's are.
 */
internal val LocalCanvasSessionRegistry = staticCompositionLocalOf<CanvasSessionRegistry?> { null }

/**
 * A host's canvas services for the shell inside [content]: the live boards its canvas_* tools edit,
 * and the views it offers (the shell keeps its own registry when [viewers] is null).
 */
@Composable
internal fun ProvideCanvasHost(
    sessions: CanvasSessionRegistry?,
    viewers: CanvasDocumentViewerRegistry?,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalCanvasSessionRegistry provides sessions,
        LocalCanvasDocumentViewerRegistry provides viewers,
        content = content,
    )
}
