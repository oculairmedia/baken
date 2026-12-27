package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints

/** Keep the page constraints at their destination while the sidebar spring moves its leading edge. */
@Composable
internal fun SidebarPageLayout(
    visible: Boolean,
    reducedMotion: Boolean,
    panelWidth: Int,
    sidebarModifier: Modifier = Modifier,
    sidebar: @Composable () -> Unit,
    page: @Composable RowScope.() -> Unit,
) {
    Layout(
        modifier = Modifier.fillMaxSize().clipToBounds().background(MaterialTheme.colorScheme.surface),
        content = {
            // AnimatedVisibility removes its child at rest; keep a measurable even then.
            Box { ShellCollapsibleSidebar(visible, reducedMotion, sidebarModifier, sidebar) }
            Row(Modifier.clipToBounds(), content = page)
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val panel = children[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
        val reserved = if (visible) panelWidth.coerceAtMost(width) else 0
        val lanes = children[1].measure(Constraints.fixed(width - reserved, height))
        layout(width, height) {
            panel.placeRelative(0, 0)
            lanes.placeRelativeWithLayer(panel.width, 0)
        }
    }
}
