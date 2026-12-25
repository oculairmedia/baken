package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.surface.composer.LocalComposerCompanion
import ca.oculair.baken.ui.chat.surface.composer.LocalMinimisedBarLayout
import ca.oculair.baken.ui.chat.surface.composer.MinimisedBarLayout
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import kotlin.math.roundToInt

private val LocalAnchors = compositionLocalOf<ComposerAnchors?> { null }

private class ComposerAnchors {
    var height by mutableIntStateOf(0)
    var dock by mutableStateOf<LayoutCoordinates?>(null)
    var page by mutableStateOf<LayoutCoordinates?>(null)
    var mini by mutableStateOf<MinimisedBarLayout?>(null)
    var root: LayoutCoordinates? = null

    private fun bounds(node: LayoutCoordinates?): Rect? {
        if (node?.isAttached != true) return null
        return root?.localBoundingBoxOf(node, clipBounds = false)
    }

    fun target(progress: Float): Rect? {
        val from = bounds(dock)
        val to = bounds(page)
        if (from == null) return to
        if (to == null) return from
        return lerp(from, to, progress)
    }
}

@Composable
internal fun ComposerAnchor(mode: ChatSurfaceMode, fallback: @Composable () -> Unit) {
    val anchors = LocalAnchors.current ?: return fallback()
    val page = mode == ChatSurfaceMode.FullScreen
    val mini = LocalMinimisedBarLayout.current
    if (!page) SideEffect { anchors.mini = mini }
    DisposableEffect(anchors, page) {
        onDispose {
            if (page) anchors.page = null else anchors.dock = null
        }
    }
    Spacer(
        Modifier.fillMaxWidth().liftAboveKeyboard()
            .onPlaced { if (page) anchors.page = it else anchors.dock = it }
            .layout { _, constraints -> layout(constraints.maxWidth, constraints.constrainHeight(anchors.height)) {} },
    )
}

/** Place after both layers, so a drag or keyboard lift is already reflected in their coordinates. */
@Composable
internal fun TravellingComposer(frame: ChatSurfaceFrame, morph: SurfaceMorph, layers: @Composable () -> Unit) {
    val anchors = remember { ComposerAnchors() }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalAnchors provides anchors, content = layers)
        val page = frame.mode == ChatSurfaceMode.FullScreen
        CompositionLocalProvider(
            LocalChatKeyboardLift provides rememberUpdatedState(0.dp),
            LocalMinimisedBarLayout provides if (page) null else anchors.mini,
            LocalComposerCompanion provides (page && LocalComposerCompanion.current),
            LocalBarTravel provides morph.fraction,
        ) {
            ComposerOverlay(anchors, morph) { ComposerPanel(frame, frame.mode, Modifier.fillMaxWidth()) }
        }
    }
}

@Composable
private fun ComposerOverlay(anchors: ComposerAnchors, morph: SurfaceMorph, content: @Composable () -> Unit) {
    Layout({ Box { content() } }, Modifier.fillMaxSize().onPlaced { anchors.root = it }) { children, area ->
        layout(area.maxWidth, area.maxHeight) {
            val target = anchors.target(morph.fraction()) ?: return@layout
            val width = target.width.roundToInt().coerceAtLeast(1)
            val bar = children.single().measure(Constraints.fixedWidth(width))
            anchors.height = bar.height
            bar.place(target.left.roundToInt(), target.bottom.roundToInt() - bar.height)
        }
    }
}
