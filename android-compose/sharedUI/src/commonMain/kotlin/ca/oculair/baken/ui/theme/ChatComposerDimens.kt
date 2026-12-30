package ca.oculair.baken.ui.theme

import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.theme.shape.EvenCornerShape
import ca.oculair.baken.ui.theme.shape.nestedCorner

/**
 * The few sizes the shared chat composer needs that are not on the
 * [LettaDimens] scale. Each is a layout fact of the composer (a breakpoint, a popover width,
 * a gesture threshold), not a spacing choice; spacing still comes from [LettaDimens.Space].
 */
internal object ChatComposerDimens {
    /** The prompt field grows with its text up to this height, then scrolls. */
    val promptMaxHeight: Dp = 120.dp

    /** The docked bar's single-line field never grows past this. */

    /** Width of a staged image's preview cell in the prompt card's carousel. */
    val attachmentItemWidth: Dp = 160.dp

    /** Height of a staged image's preview cell in the prompt card's carousel. */
    val attachmentItemHeight: Dp = 96.dp

    /** How far above its chip a composer popover sits. */
    val popoverGap: Dp = 6.dp

    val permissionModePopoverWidth: Dp = 280.dp

    /** The share column in the context breakdown, wide enough for "100%". */
    val contextShareColumn: Dp = 52.dp

    /** The `@` mention suggestions cap at this height and scroll. */
    val mentionPickerMaxHeight: Dp = 320.dp

    /** Swipe-up-to-canvas: commit past this distance... */
    val swipeDistanceThreshold: Dp = 32.dp

    /** ...or this upward velocity per second at release. */
    val swipeVelocityThresholdPerSecond: Dp = 800.dp

    /** Upward travel before the swipe claims the gesture from the card. */
    val swipeSlop: Dp = 12.dp

    /** The attachment preview's scrim. */
    const val previewScrimAlpha: Float = 0.72f

}

/**
 * The Touch composer bar, lifted from the legacy Android composer
 * (feature-chat ChatComposer + designsystem LettaInputBar) so the shared page draws the same bar.
 */
internal object TouchComposerDimens {
    /** The "+" and send/stop slots: the rail's touch target. */
    val actionTarget: Dp = LettaDimens.Orb.railSlotWidth

    /** What is seen of a filled control ("+", Send, Stop) inside its target, and the glyph of every control. */
    val attachButton: Dp = 40.dp
    val attachIcon: Dp = 20.dp
    val actionIcon: Dp = attachIcon

    /** The bar's one corner, at rest and open. */
    val corner: Dp = 28.dp

    /**
     * How far the bar's rounded top reaches above its straight sides, with some room to spare. What is
     * behind the bar (the page, or the canvas on the canvas page) runs on under this band, so the
     * corners show it.
     */
    val cornerReach: Dp = corner * CORNER_REACH

    /** A hair of tonal lift once engaged. */
    val engagedElevation: Dp = LettaDimens.Space.hair
    val restingElevation: Dp = 0.dp

    /** Keyboard inset, in px, at which the bar is fully compact. */
    const val imeInsetForCompactPx: Float = 96f

    /** Around the controls' targets, alike on every side and host; what is seen of a control sits [controlInset] in. */
    val barPadding: Dp = LettaDimens.Space.md
    val controlInset: Dp = barPadding + (actionTarget - attachButton) / 2

    /** Where text and bare glyphs start on both sides of the bar: the page's gutter, so they stand under the replies. */
    val contentLine: Dp = LettaDimens.Space.lg

    /** How far a bare glyph's seat moves out so that what is seen of the glyph, not its target, is on [contentLine]. */
    val glyphShift: Dp = barPadding + (actionTarget - attachIcon * GLYPH_INK) / 2 - contentLine

    /** The drawn share of a line icon's box. */
    private const val GLYPH_INK = 11f / 12f

    /** A control's corners follow the bar's: what is seen of it, and its whole target. */
    val controlShape: Shape = EvenCornerShape(nestedCorner(corner, controlInset))
    val targetShape: Shape = EvenCornerShape(nestedCorner(corner, barPadding))

    val horizontalPadding: Dp = LettaSpacingTokens.SM.dp
    val itemSpacing: Dp = LettaSpacingTokens.XS.dp

    /**
     * The narrowest the prompt field may get beside the bar's trailing actions; a bar that would
     * squeeze it further moves the voice-mode button into the "+" sheet.
     */
    val minFieldWidth: Dp = 150.dp

    /** The "+" shrinks a touch while pressed. */
    const val pressedScale: Float = 0.96f

    /** The page's companion above the bar while the agent works (legacy ChatComposerCompanion). */
    val companion: Dp = 64.dp

    /** The action sheet's list caps at this height and scrolls. */
    val sheetListMaxHeight: Dp = 320.dp

    /** The leading icon of an action sheet row. */
    val sheetIcon: Dp = LettaDimens.Space.xl

    /** An action sheet row's tonal lift and corner at rest, and pressed. */
    val sheetItemElevation: Dp = LettaElevationTokens.ACTION_SHEET_ITEM_RESTING.dp
    val sheetItemCorner: Dp = LettaShapeTokens.ACTION_RADIUS.dp
    val sheetItemPressedElevation: Dp = LettaElevationTokens.ACTION_SHEET_ITEM_PRESSED.dp
    val sheetItemPressedCorner: Dp = LettaShapeTokens.LIST_RADIUS.dp
}

/** The page runs on under the bar for this many corner radii, so no gap shows beside the curve. */
private const val CORNER_REACH = 1.6f
