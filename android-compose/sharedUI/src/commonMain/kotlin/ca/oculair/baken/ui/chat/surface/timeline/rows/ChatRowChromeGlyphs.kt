package ca.oculair.baken.ui.chat.surface.timeline.rows

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import ca.oculair.baken.ui.components.ArrowGlyph
import ca.oculair.baken.ui.components.PagerBar
import ca.oculair.baken.ui.components.foundation.StatusGlyph
import ca.oculair.baken.ui.components.line.ArrowDirection
import ca.oculair.baken.ui.components.line.PagerLabel
import ca.oculair.baken.ui.components.line.PagerStep
import ca.oculair.baken.ui.components.line.StatusTone

/*
 * The timeline's chrome (its scroll-to-latest buttons, a deferred body's pager, the failure panel)
 * draws the shared glyphs too. The timeline package reaches ui.components only through its rows
 * (a direct import would close an import cycle), so these hand the shared components straight on.
 */

/** The shared [ArrowGlyph], for the timeline's chrome. */
@Composable
internal fun TimelineArrow(direction: ArrowDirection, contentDescription: String?, modifier: Modifier = Modifier, size: Dp? = null) {
    ArrowGlyph(direction, contentDescription, modifier, size)
}

/** The shared [StatusGlyph], for the timeline's chrome. */
@Composable
internal fun TimelineStatusGlyph(tone: StatusTone, size: Dp, modifier: Modifier = Modifier) {
    StatusGlyph(tone, modifier, size = size)
}

/** The shared [PagerBar], for the timeline's chrome. */
@Composable
internal fun TimelinePager(label: PagerLabel, back: PagerStep, forward: PagerStep, modifier: Modifier = Modifier) {
    PagerBar(label, back, forward, modifier)
}
