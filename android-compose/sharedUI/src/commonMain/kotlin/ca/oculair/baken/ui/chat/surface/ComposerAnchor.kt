package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.surface.composer.LocalMinimisedBarLayout
import ca.oculair.baken.ui.chat.surface.composer.MinimisedBarLayout
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ComposerAnchors

internal val LocalAnchors = compositionLocalOf<ComposerAnchors<MinimisedBarLayout>?> { null }

@Composable
internal fun ComposerAnchor(mode: ChatSurfaceMode, fallback: @Composable () -> Unit) {
    val anchors = LocalAnchors.current ?: return fallback()
    val page = mode == ChatSurfaceMode.FullScreen
    val mini = LocalMinimisedBarLayout.current
    if (!page) {
        SideEffect { anchors.mini = mini }
        DisposableEffect(anchors) { onDispose { anchors.dock = null } }
    }
    Spacer(
        Modifier.fillMaxWidth().liftAboveKeyboard()
            .testTag(if (page) "composer-page-anchor" else "composer-dock-anchor")
            .then(if (page) Modifier else Modifier.onPlaced { anchors.dock = it })
            .layout { _, constraints -> layout(constraints.maxWidth, constraints.constrainHeight(anchors.height)) {} },
    )
}

/** Both desktop anchors move themselves. Sampling either before its sibling has been placed
 * mixes the previous frame's panel position with this frame's column inset. */
internal fun panelEndpoint(
    dock: ChatDockState,
    keyboard: androidx.compose.runtime.State<Dp>,
    morph: SurfaceMorph,
): (androidx.compose.ui.unit.Density.(Constraints) -> Rect?)? {
    val movingDock = dock.geometry.collapsed || dock.foldFrom != null || dock.snapping
    if (!morph.morphing && movingDock) return null
    return { area ->
        val width = area.maxWidth.toDp().value
        val height = (area.maxHeight.toDp() - keyboard.value).value.coerceAtLeast(0f)
        val docked = dock.rectIn(width, height)
        val page = ca.oculair.baken.ui.chat.session.ChatDockRect(0f, 0f, width, height)
        val rect = morphRect(docked, page, morph.fraction())
        Rect(rect.left.dp.toPx(), rect.top.dp.toPx(), rect.right.dp.toPx(), rect.bottom.dp.toPx())
    }
}
