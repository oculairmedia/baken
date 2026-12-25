package ca.oculair.baken.ui.components.field

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.ui.theme.tokens.LettaFieldTokens
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion

/** Where a text input is: at rest, under the pointer, or holding focus (its own or a control's inside it). */
internal enum class LettaFieldState { Rest, Hover, Focus }

/** The look a field's border shows (tests read it; pixels cannot be asserted). */
internal val LettaFieldStateKey = SemanticsPropertyKey<LettaFieldState>("LettaFieldState")
internal var SemanticsPropertyReceiver.lettaFieldState by LettaFieldStateKey

/** A field container's pointer and focus, for [state]; remember one per container ([rememberLettaField]). */
@Stable
internal class LettaFieldInteraction internal constructor() {
    internal val hover: MutableInteractionSource = MutableInteractionSource()
    internal var focused: Boolean by mutableStateOf(false)

    /** Focus wins over hover: a focused field keeps its look while the pointer passes. */
    @Composable
    internal fun state(): LettaFieldState {
        val hovered by hover.collectIsHoveredAsState()
        return when {
            focused -> LettaFieldState.Focus
            hovered -> LettaFieldState.Hover
            else -> LettaFieldState.Rest
        }
    }
}

@Composable
internal fun rememberLettaField(): LettaFieldInteraction = remember { LettaFieldInteraction() }

/**
 * Tracks [field] on a text input's container: the pointer over it, and focus anywhere inside it (the
 * field itself or one of its controls, like CSS's focus-within). Exposes [state] to semantics.
 */
internal fun Modifier.lettaField(field: LettaFieldInteraction, state: LettaFieldState): Modifier =
    this
        .hoverable(field.hover)
        .onFocusChanged { field.focused = it.hasFocus }
        .semantics { lettaFieldState = state }

/**
 * A text input's border for [state]: `outlineVariant` as a hairline at
 * rest, `outline` under the pointer, `primary` while focused, always [LettaFieldTokens.border] wide so
 * nothing inside moves. The colour eases between looks, at once under reduced motion.
 */
@Composable
internal fun lettaFieldBorder(state: LettaFieldState): BorderStroke {
    val scheme = MaterialTheme.colorScheme
    val target = when (state) {
        LettaFieldState.Rest -> scheme.outlineVariant.copy(alpha = LettaFieldTokens.REST_ALPHA)
        LettaFieldState.Hover -> scheme.outline
        LettaFieldState.Focus -> scheme.primary
    }
    return BorderStroke(LettaFieldTokens.border, easedFieldColor(target))
}

/**
 * Touch: a field's look is a quiet hairline along its top edge only, never a ring around it. It runs between the
 * [corner]s and fades out towards both, a little stronger while the field is focused.
 */
@Composable
internal fun Modifier.lettaFieldTopLine(
    state: LettaFieldState,
    corner: () -> Dp,
    landing: androidx.compose.runtime.State<Float?>?,
    tracking: Boolean,
): Modifier {
    val scheme = MaterialTheme.colorScheme
    val focused = state == LettaFieldState.Focus
    val engaged = scheme.primary.copy(alpha = LettaFieldTokens.TOP_LINE_FOCUS_ALPHA)
    val rest = scheme.outlineVariant.copy(alpha = LettaFieldTokens.REST_ALPHA)
    val fallback = androidx.compose.runtime.key(tracking) { easedFieldColor(if (focused) engaged else rest) }
    return drawWithContent {
        val color = landing?.value?.let { androidx.compose.ui.graphics.lerp(rest, engaged, it) } ?: fallback
        drawContent()
        val height = LettaFieldTokens.border.toPx()
        val inset = corner().toPx().coerceAtMost(size.width / 2)
        val line = Brush.horizontalGradient(
            listOf(color.copy(alpha = 0f), color, color, color.copy(alpha = 0f)),
            startX = inset,
            endX = size.width - inset,
        )
        drawRect(line, topLeft = Offset(inset, 0f), size = Size(size.width - 2 * inset, height))
    }
}

@Composable
private fun easedFieldColor(target: Color): Color {
    val color by animateColorAsState(
        targetValue = target,
        animationSpec = if (LocalLettaReducedMotion.current) snap() else tween(LettaFieldTokens.BORDER_MILLIS),
        label = "lettaFieldBorder",
    )
    return color
}
