package ca.oculair.baken.ui.theme

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Sizes and colours owned by one designsystem component each, named here so the component reads
 * them rather than writing its own numbers. Shared scale values (spacing, controls, radii) come from
 * LettaDimens and MaterialTheme.shapes; only what is specific to one component lives here.
 */

/** CardGroup: corner of a lone, first, last or pressed card, the expressive outer radius. */
internal val CardGroupOuterCorner: Dp = 20.dp

/** CardGroup: corner where two cards meet, nearly square so the group reads as one block. */
internal val CardGroupInnerCorner: Dp = 4.dp

/**
 * A glow's outer gradient stop. A glow fades to its own hue at this alpha rather than to
 * `Color.Transparent` (transparent black), so the unpremultiplied gradient does not darken towards
 * its edge.
 */
internal const val GLOW_EDGE_ALPHA: Float = 0f

/** MathBlock: minimum height of a display-mode equation while KaTeX lays it out. */
internal val MathDisplayMinHeight: Dp = 60.dp

/** MermaidDiagram full screen: the faint surface wash behind the diagram, over the dark scrim (a fill, not text). */
internal const val MERMAID_VIEWPORT_FILL_ALPHA: Float = 0.08f

/** ThinkingTextToken: the dim ink either side of the sweep's bright band (a shimmer gradient stop). */
private const val THINKING_SWEEP_TAIL_ALPHA: Float = 0.45f

