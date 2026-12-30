package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.util.lerp

/** The parts [ChatBarLayout] places. [Controls] is the expanded control row's area, drawn by nobody. */
internal enum class ChatBarPart { Controls, Leading, Field, Mode, Trailing }

/**
 * The bar's distances: [line] above and below the resting text and below the open bar's, [above] the open bar's text,
 * beside the resting text, and [start], where the open bar's text starts, measured from the bar's side and so including
 * the [padding] around this layout.
 */
@Immutable
internal class ChatBarSpacing(val line: Dp, val above: Dp, val besideText: Dp, val start: Dp, val padding: Dp)

/** How far the outermost control of each side moves out from the bar's padding; read while measuring only. */
@Immutable
internal class ChatBarShift(val leading: () -> Dp, val trailing: () -> Dp)

private const val MODE_START_SCALE = 0.6f

/** The permission mode has no place in the resting bar, so it grows out of the control row as the bar opens. */
internal fun GraphicsLayerScope.growIn(progress: Float) {
    alpha = progress.coerceIn(0f, 1f)
    val scale = lerp(MODE_START_SCALE, 1f, progress)
    scaleX = scale
    scaleY = scale
}

/**
 * Places the chat bar's parts for [progress]: 0 is the resting line (leading, field, trailing side by side), 1 the
 * expanded bar (the field across the full width, the controls on their own line under it). In between each part is on
 * its straight way from one place to the other, and the height with it. [progress] is read while measuring only, so a
 * frame of the movement recomposes nothing.
 */
@Composable
internal fun ChatBarLayout(
    progress: () -> Float,
    spacing: ChatBarSpacing,
    shift: ChatBarShift,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content, modifier) { measurables, constraints ->
        fun part(part: ChatBarPart): Measurable? = measurables.firstOrNull { it.layoutId == part }
        val t = progress()
        val width = constraints.maxWidth
        val loose = Constraints(maxWidth = width)
        val leading = part(ChatBarPart.Leading)?.measure(loose)
        val trailing = part(ChatBarPart.Trailing)?.measure(loose)
        val mode = part(ChatBarPart.Mode)?.measure(loose)

        val line = spacing.line.roundToPx()
        val above = spacing.above.roundToPx()
        val gap = spacing.besideText.roundToPx()
        // Rounded as a whole, so that the text meets what else stands on this line at any density.
        val edge = spacing.start.roundToPx() - spacing.padding.roundToPx()
        val leadingX = -shift.leading().roundToPx()
        val trailingX = width + shift.trailing().roundToPx() - trailing.widthOrZero()
        val restX = if (leading == null || leading.width == 0) edge else leadingX + leading.width + gap
        val restEnd = if (trailing.widthOrZero() == 0) width - edge else trailingX - gap
        val restWidth = (restEnd - restX).coerceAtLeast(0)
        val openWidth = (width - edge * 2).coerceAtLeast(0)
        val field = part(ChatBarPart.Field)?.measure(Constraints.fixedWidth(lerp(restWidth, openWidth, t).coerceIn(0, width)))

        val fieldHeight = field?.height ?: 0
        val buttons = maxOf(leading.heightOrZero(), trailing.heightOrZero())
        val restHeight = maxOf(buttons, fieldHeight + line * 2)
        val fieldLine = above + fieldHeight + line
        val openRow = maxOf(buttons, mode.heightOrZero())
        val height = lerp(restHeight, fieldLine + openRow, t).coerceAtLeast(0)
        val controls = part(ChatBarPart.Controls)?.measure(Constraints.fixed(openWidth, openRow))
        // The buttons keep their side of the bar and only change lines.
        val buttonCentre = lerp(restHeight / 2, fieldLine + openRow / 2, t)

        layout(width, height) {
            controls?.place(edge, fieldLine)
            field?.placeRelative(lerp(restX, edge, t), lerp((restHeight - fieldHeight) / 2, above, t))
            leading?.placeRelative(leadingX, buttonCentre - leading.height / 2)
            mode?.placeRelative(trailingX - mode.width, buttonCentre - mode.height / 2)
            trailing?.placeRelative(trailingX, buttonCentre - trailing.height / 2)
        }
    }
}

private fun Placeable?.widthOrZero(): Int = this?.width ?: 0

private fun Placeable?.heightOrZero(): Int = this?.height ?: 0
