package ca.oculair.baken.ui.chat.surface

import androidx.compose.ui.graphics.TransformOrigin
import ca.oculair.baken.ui.chat.surface.composer.chatbar.CardClip
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ComposerAnchors
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import ca.oculair.baken.data.chat.layout.ChatViews
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.chat.surface.composer.CompanionLayer
import ca.oculair.baken.ui.chat.surface.composer.LocalCompanionLayer
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.surface.composer.LocalComposerCompanion
import ca.oculair.baken.ui.chat.surface.composer.LocalMinimisedBarLayout
import ca.oculair.baken.ui.chat.surface.composer.MinimisedBarLayout
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import kotlin.math.roundToInt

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

/** Place after both layers, so a drag or keyboard lift is already reflected in their coordinates. */
@Composable
internal fun TravellingComposer(frame: ChatSurfaceFrame, morph: SurfaceMorph, folded: Boolean = false, layers: @Composable () -> Unit) {
    val anchors = remember { ComposerAnchors<MinimisedBarLayout>() }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalAnchors provides anchors, content = layers)
        val page = frame.mode == ChatSurfaceMode.FullScreen
        val keyboard = LocalChatKeyboardLift.current
        val foot: (() -> Dp)? = if (page || morph.morphing) ({ keyboard.value }) else null
        val panel = if (touchStyle()) null else frame.dock
        CompositionLocalProvider(
            LocalChatKeyboardLift provides rememberUpdatedState(0.dp),
            LocalMinimisedBarLayout provides if (page && !morph.morphing) null else anchors.mini,
            // The dock owns its badge even on the return leg. Only the page owns the prompt seat.
            LocalCompanionLayer provides CompanionLayer.Page,
            LocalComposerCompanion provides ((page || morph.morphing) && LocalComposerCompanion.current),
            LocalBarTravel provides morph.fraction,
        ) {
            ComposerOverlay(anchors, morph, foot, folded, panel?.let { panelEndpoint(it, keyboard, morph) }) {
                ComposerPanel(frame, frame.mode, Modifier.fillMaxWidth())
            }
        }
    }
}

/** [footLift] is the full chat's: how far above the window bottom travel ends. */
@Composable
private fun ComposerOverlay(
    anchors: ComposerAnchors<MinimisedBarLayout>,
    morph: SurfaceMorph,
    footLift: (() -> Dp)?,
    folded: Boolean,
    panel: (androidx.compose.ui.unit.Density.(Constraints) -> Rect?)?,
    content: @Composable () -> Unit,
) {
    val hidden = footLift == null && folded
    val touch = touchStyle()
    val first = LocalChatLane.current.firstOrNull()?.first == ChatViews.COMPOSER
    val semantics = if (hidden) Modifier.clearAndSetSemantics {} else Modifier
    val root = Modifier.fillMaxSize().then(semantics)
    Layout({ Box(Modifier.testTag("composer-live-stack")) { content() } }, root) { children, area ->
        val page = morph.fraction() == 1f && !morph.morphing
        val measured = if (page) children.single().measure(Constraints.fixedWidth(area.maxWidth)) else null
        if (measured != null) anchors.height = measured.height
        val panelBounds = panel?.invoke(this, area)
        layout(area.maxWidth, area.maxHeight) {
            morph.onPlaced(morph.fraction())
            val foot = footLift?.let { Rect(0f, 0f, area.maxWidth.toFloat(), area.maxHeight - it().toPx()) }
            // A paged transcript can move its reservation during remeasurement. The settled
            // page always ends at the keyboard, independent of the list's current placement.
            val target = panelBounds ?: anchors.target(coordinates, morph.fraction(), foot) ?: return@layout
            // Both desktop anchors already grow with the panel. Move the full-page
            // column inset with them instead of snapping to a cap halfway through.
            val excess = if (touch) 0 else (area.maxWidth - ChatColumnMaxWidth.roundToPx()).coerceAtLeast(0)
            val inset = if (page) 0f else excess * morph.fraction() / 2f
            // The bar is laid out at its full width and drawn at the scale of the card it grows with.
            val scale = anchors.scaleAt(morph.fraction())
            val card = anchors.cardBounds(coordinates)
            val width = ((target.width - 2 * inset) / scale).roundToInt().coerceAtLeast(1)
            val bar = measured ?: children.single().measure(Constraints.fixedWidth(width))
            anchors.height = bar.height
            // Change just the page end of the path. The first slot starts at zero even while
            // the page itself is still growing; the default slot never follows list remeasurement.
            val rise = if (first && foot != null) (foot.bottom - bar.height) * morph.fraction() else 0f
            val top = target.bottom - bar.height - rise
            bar.placeWithLayer((target.left + inset).roundToInt(), top.roundToInt()) {
                alpha = anchors.opacityAt(morph.fraction())
                clip = card != null && morph.fraction() == 0f
                shape = CardClip((card?.height ?: target.height) / scale)
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(0f, 1f)
            }
        }
    }
}

/** Both desktop anchors move themselves. Sampling either before its sibling has been placed
 * mixes the previous frame's panel position with this frame's column inset. */
private fun panelEndpoint(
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
