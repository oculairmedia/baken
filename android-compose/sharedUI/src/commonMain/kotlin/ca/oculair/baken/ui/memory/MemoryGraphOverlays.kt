package ca.oculair.baken.ui.memory

import ca.oculair.baken.ui.components.foundation.LettaPanel
import ca.oculair.baken.ui.theme.lettaPageGutter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import ca.oculair.baken.data.memory.MemoryGraphNodeKind
import ca.oculair.baken.data.memory.graph.MemoryGraphView
import ca.oculair.baken.ui.components.foundation.LettaChipTab
import ca.oculair.baken.ui.components.LettaSwatch
import ca.oculair.baken.ui.components.lettaHorizontalFadingEdges
import ca.oculair.baken.ui.components.lettaCount
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.LettaDimens

/**
 * The legend, which is also the kind filter, above the canvas: one chip per node kind in the graph, its swatch the
 * nodes' colour and its count how many there are. The last enabled kind cannot be switched off.
 */
@Composable
internal fun MemoryKindFilterBar(
    view: MemoryGraphView,
    counts: Map<MemoryGraphNodeKind, Int>,
    onToggle: (MemoryGraphNodeKind) -> Unit,
    wide: Boolean,
) {
    val palette = rememberMemoryGraphPalette()
    // One row above the canvas (never over it), scrolling sideways when a phone is too narrow.
    val scroll = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Fade whichever edge has more chips beyond it (the rail's shared fade, sideways).
            .lettaHorizontalFadingEdges(
                startFadeAlpha = if (scroll.canScrollBackward) 1f else 0f,
                endFadeAlpha = if (scroll.canScrollForward) 1f else 0f,
                fadeLength = LettaDimens.Space.xxl,
            )
            .horizontalScroll(scroll)
            .padding(
                horizontal = lettaPageGutter(wide),
                vertical = LettaDimens.Space.xs,
            ),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        view.kindsPresent.forEach { kind ->
            val enabled = view.isKindEnabled(kind)
            val count = counts[kind]?.let { " " + lettaCount(it) }.orEmpty()
            val swatch = palette.kindColor(kind)
            LettaChipTab(
                text = memoryNodeKindLabel(kind) + count,
                active = enabled,
                onClick = { onToggle(kind) },
                role = Role.Checkbox,
                leading = { LettaSwatch(if (enabled) swatch else swatch.copy(alpha = LettaDimens.Alpha.disabled)) },
            )
        }
    }
}

/**
 * Zoom in / out / fit: buttons keep pan/zoom reachable without a pinch or wheel. [fitOnly] (a
 * phone, where pinch zooms) keeps just the fit button.
 */
@Composable
internal fun MemoryGraphZoomControls(
    viewportState: MemoryGraphViewportState,
    onFit: () -> Unit,
    fitOnly: Boolean,
    modifier: Modifier = Modifier,
) {
    LettaPanel(modifier = modifier, border = true) {
        Column {
            if (!fitOnly) {
                IconButton(onClick = { viewportState.zoomBy(ZOOM_STEP) }) {
                    Icon(LettaIcons.ZoomIn, contentDescription = "Zoom in")
                }
                IconButton(onClick = { viewportState.zoomBy(1f / ZOOM_STEP) }) {
                    Icon(LettaIcons.ZoomOut, contentDescription = "Zoom out")
                }
            }
            IconButton(onClick = onFit) {
                Icon(LettaIcons.FitToView, contentDescription = "Fit graph")
            }
        }
    }
}

private const val ZOOM_STEP = 1.4f
