package ca.oculair.baken.ui.shell.workspace

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints

@Composable
internal fun rememberSidebarMotion(visible: Boolean, reducedMotion: Boolean): MutableTransitionState<Boolean> =
    remember(reducedMotion, reducedMotion && visible) { MutableTransitionState(visible) }.apply { targetState = visible }

/**
 * Slide a full-width page beside the panel and clip its trailing edge to the viewport. Only a
 * settled open panel reserves space, using its measured width (including the divider). Closing
 * releases that space immediately; reversing an unfinished opening never narrows the page.
 */
@Composable
internal fun SidebarPageLayout(
    visible: Boolean,
    reducedMotion: Boolean,
    sidebarModifier: Modifier = Modifier,
    sidebar: @Composable () -> Unit,
    page: @Composable RowScope.() -> Unit,
) {
    val motion = rememberSidebarMotion(visible, reducedMotion)
    Layout(
        modifier = Modifier.fillMaxSize().clipToBounds(),
        content = {
            // AnimatedVisibility removes its child at rest; keep a measurable even then.
            Box { ShellCollapsibleSidebar(visible, reducedMotion, sidebarModifier, motion, sidebar) }
            Row(Modifier.clipToBounds(), content = page)
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val panel = children[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
        val reserved = if (visible && motion.isIdle) panel.width else 0
        val lanes = children[1].measure(Constraints.fixed(width - reserved, height))
        layout(width, height) {
            panel.placeRelative(0, 0)
            lanes.placeRelativeWithLayer(panel.width, 0)
        }
    }
}
