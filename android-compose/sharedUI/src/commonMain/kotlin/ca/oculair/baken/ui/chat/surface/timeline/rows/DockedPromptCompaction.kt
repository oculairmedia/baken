package ca.oculair.baken.ui.chat.surface.timeline.rows

import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp

/**
 * How far a docked prompt's images shrink. The pinned copy of a prompt
 * provides one; the prompt's own row in the list never sees one, so it keeps its full size.
 */
@Stable
internal interface DockedPromptCompaction {
    /** The px the docked copy should give up right now. Read at measure time only, never in composition. */
    fun shrinkPx(): Int

    /** What the images actually gave up in this measure pass, so the copy knows its natural height. */
    fun reportShrink(px: Int)
}

/** The docked copy's compaction; null outside it (the list's rows). */
internal val LocalDockedPromptCompaction = staticCompositionLocalOf<DockedPromptCompaction?> { null }

/**
 * Crops its content's height while docked, so a prompt's image becomes a strip no taller than [cap] and as wide as
 * before: a tall screenshot no longer costs the reply its room. The content keeps its natural size and stays centred
 * behind the [shape] it is cut to, so taps still land on the image, and the height follows
 * [DockedPromptCompaction.shrinkPx] at layout time: a scroll relayouts the copy but never recomposes it.
 */
internal fun Modifier.dockedCompaction(compaction: DockedPromptCompaction?, cap: Dp, shape: Shape): Modifier {
    if (compaction == null) return this
    return clip(shape).layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val natural = placeable.height
        val shrink = compaction.shrinkPx().coerceIn(0, (natural - cap.roundToPx()).coerceAtLeast(0))
        compaction.reportShrink(shrink)
        layout(placeable.width, natural - shrink) { placeable.placeRelative(0, -shrink / 2) }
    }
}
