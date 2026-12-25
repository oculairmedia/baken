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

/** The bar's distances: above and below the text, extra [room] around the resting line, and beside the resting text. */
@Immutable
internal class ChatBarSpacing(val line: Dp, val room: Dp, val besideText: Dp)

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
internal fun ChatBarLayout(progress: () -> Float, spacing: ChatBarSpacing, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        fun part(part: ChatBarPart): Measurable? = measurables.firstOrNull { it.layoutId == part }
        val t = progress()
        val width = constraints.maxWidth
        val loose = Constraints(maxWidth = width)
        val leading = part(ChatBarPart.Leading)?.measure(loose)
        val trailing = part(ChatBarPart.Trailing)?.measure(loose)
        val mode = part(ChatBarPart.Mode)?.measure(loose)

        val line = spacing.line.roundToPx()
        val room = spacing.room.roundToPx()
        val gap = spacing.besideText.roundToPx()
        val restX = leading.widthOrZero() + gap
        val restWidth = (width - restX - gap - trailing.widthOrZero()).coerceAtLeast(0)
        val field = part(ChatBarPart.Field)?.measure(Constraints.fixedWidth(lerp(restWidth, width, t).coerceIn(0, width)))

        val fieldHeight = field?.height ?: 0
        val buttons = maxOf(leading.heightOrZero(), trailing.heightOrZero())
        val restHeight = maxOf(buttons, fieldHeight + line * 2) + room * 2
        val fieldLine = fieldHeight + line * 2
        val openRow = maxOf(buttons, mode.heightOrZero())
        val height = lerp(restHeight, fieldLine + openRow, t).coerceAtLeast(0)
        val controls = part(ChatBarPart.Controls)?.measure(Constraints.fixed(width, openRow))
        // The buttons keep their side of the bar and only change lines.
        val buttonCentre = lerp(restHeight / 2, fieldLine + openRow / 2, t)

        layout(width, height) {
            controls?.place(0, fieldLine)
            field?.placeRelative(lerp(restX, 0, t), lerp((restHeight - fieldHeight) / 2, line, t))
            leading?.placeRelative(0, buttonCentre - leading.height / 2)
            mode?.placeRelative(width - trailing.widthOrZero() - mode.width, buttonCentre - mode.height / 2)
            trailing?.placeRelative(width - trailing.width, buttonCentre - trailing.height / 2)
        }
    }
}

private fun Placeable?.widthOrZero(): Int = this?.width ?: 0

private fun Placeable?.heightOrZero(): Int = this?.height ?: 0
