package ca.oculair.baken.ui.theme

import androidx.compose.ui.unit.Dp
import ca.oculair.baken.ui.theme.tokens.LettaFeedbackMotion
import androidx.compose.ui.unit.dp

/**
 * The few sizes the shared chat rows need that the [LettaDimens] scale
 * does not name. Each one bounds content the transcript must not let grow without limit.
 */
internal object ChatRowDimens {
    /** Cap for an expanded user prompt: tall enough to read, never a full viewport. */
    val promptExpandedMaxHeight: Dp = 340.dp

    /** A tool step's inset grows to this height, then scrolls. */
    val toolInsetMaxHeight: Dp = 160.dp

    /** Several tool steps share a viewport this tall, then it scrolls. */
    val toolGroupMaxHeight: Dp = 230.dp

    /** Chat-anchored A2UI stays bounded; past this the surface scrolls internally. */
    val a2uiMaxHeight: Dp = 360.dp

    /** Placeholder height until an attached image has a decoded aspect ratio. */
    val imageSingleHeight: Dp = 220.dp

    /** A single attached image fits whole inside this height, landscape or portrait; it is never upscaled. */
    val imageSingleMaxHeight: Dp = 280.dp

    /** A single attached image's width cap on a pointer host; a phone keeps the bubble's width. */
    val imageSingleMaxWidth: Dp = 360.dp

    /** Width of each cell of a message's image carousel. */
    val carouselItemWidth: Dp = 220.dp

    /** Height of each cell of a message's image carousel. */
    val carouselItemHeight: Dp = 160.dp

    /** Pinned prompt thumbnails: small enough that the sticky card never blows the fold. */
    val thumbnailWidth: Dp = 56.dp
    val thumbnailHeight: Dp = 40.dp

    /** Clamped user prompt line count. */
    const val promptCollapsedMaxLines: Int = 3

    /** Lines a tool step's inset keeps of an output, from its end, before it says how much is hidden. */
    const val toolOutputVisibleLines: Int = 200

    /** Diff rows rendered before the block stops (the copy action still carries everything). */
    const val diffVisibleLines: Int = 200

    /** Images shown in the docked prompt's thumbnail strip before the rest collapse to a "+N" count. */
    const val stripMaxImages: Int = 6

    /** A docked (sticky) prompt's image is cut to a strip of this height, still a full touch target. */
    val dockedPromptImageMaxHeight: Dp = LettaDimens.Control.minTouchTarget

    /** How long the copy affordance shows its "copied" check, in ms: the shared [LettaFeedbackMotion.COPIED_MILLIS]. */
    const val copiedFeedbackMillis: Long = LettaFeedbackMotion.COPIED_MILLIS
}

/**
 * Background tints for the chat rows. These colour a SURFACE (a diff row, an error inset),
 * never content, which is why they sit under the content-alpha floor.
 */
internal object ChatRowAlpha {
    /** Added / removed diff row wash. */
    const val diffRowTint: Float = 0.12f

    /** Muted stderr and removed text inside a tool step's inset. */
    const val insetMutedInk: Float = 0.8f

    /** Hover wash behind the assistant copy action. */
    const val hoverSurface: Float = 0.94f

    /** Side/bottom outline of the user prompt card. */
    const val promptEdge: Float = 0.8f

    /** Copy action at rest when the row is hovered but the control is not. */
    const val copyIdle: Float = 0.6f

    /** Full-screen image viewer scrim. */
    const val viewerScrim: Float = 0.88f

    // The legacy Android timeline's muted text (RunActivityDisclosure, MessageReasoning,
    // DeliveryTimeText), lifted so the shared rows match it.

    /** A run header's title while the run is working. */
    const val workingTitle: Float = 0.88f

    /** The "You" label on a prompt bubble. */
    const val userRoleLabel: Float = 0.7f

    /** The "Inter-agent" label on another agent's bubble. */
    const val interAgentLabel: Float = 0.85f

    /** The newest reply's delivery time, drawn at this layer alpha. */
    const val deliveryTime: Float = 0.5f

    /** The faded tails of the thinking row's sweeping gradient. */
    const val thinkingTail: Float = 0.45f
}
