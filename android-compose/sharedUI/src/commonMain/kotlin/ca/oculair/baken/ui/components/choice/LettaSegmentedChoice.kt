package ca.oculair.baken.ui.components.choice

import androidx.compose.runtime.Immutable

/**
 * What a [LettaSegmentedControl] shows: its [segments] and which one is [selected] (by key).
 * [enabled] false disables every segment. [iconOnly] draws each segment's icon without its label
 * (the label is still what a screen reader says), so every segment then needs an icon. [showCheck]
 * false leaves a segment without an icon bare, for a row of short labels that must fit a phone; the
 * selected segment's fill says which is on. [tagPrefix] tags each segment `tagPrefix + key`.
 * [compact] fits a narrow column (the agent panel beside the rail): a smaller label and a tighter
 * inset in each segment, so a few short labels show whole where the default would cut them short.
 */
@Immutable
internal data class LettaSegmentedChoice(
    val segments: List<LettaSegment>,
    val selected: String,
    val enabled: Boolean = true,
    val iconOnly: Boolean = false,
    val showCheck: Boolean = true,
    val tagPrefix: String? = null,
    val compact: Boolean = false,
)
