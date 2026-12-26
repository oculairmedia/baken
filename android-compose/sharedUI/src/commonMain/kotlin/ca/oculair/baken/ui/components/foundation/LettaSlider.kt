package ca.oculair.baken.ui.components.foundation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.material3.SliderState
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.theme.tokens.LettaComponentDimens

/**
 * The one slider: a slim track, a small round thumb and no tick marks. Material's expressive
 * defaults draw a thick track, a dot for every step and a tall bar for a thumb, which is loud beside
 * the quiet tonal surfaces around it. Here the active track and the thumb are the primary and the
 * inactive track is the neutral surfaceVariant; a slider with [steps] still snaps to them, it just
 * does not draw them.
 *
 * [value], [valueRange], [steps], [enabled] and [onValueChangeFinished] mean what they mean on
 * Material's `Slider`. Semantics (a content description, a state description, a test tag) belong to
 * the caller and are set on [modifier].
 */
@Composable
internal fun LettaSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = SliderDefaults.colors(
        thumbColor = scheme.primary,
        activeTrackColor = scheme.primary,
        inactiveTrackColor = scheme.surfaceVariant,
    )
    // Compose 1.13 takes a custom thumb/track only through SliderState; the caller's value stays the source of truth.
    val state = remember(steps, valueRange) { SliderState(value, steps, valueRange) }
    SideEffect { state.value = value }
    Slider(
        state = state,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
        colors = colors,
        thumb = { LettaSliderThumb(colors, enabled) },
        track = { state ->
            SliderDefaults.Track(
                sliderState = state,
                modifier = Modifier.height(LettaComponentDimens.sliderTrackHeight),
                enabled = enabled,
                colors = colors,
                drawStopIndicator = null,
                drawTick = { _, _ -> },
                thumbTrackGapSize = 0.dp,
            )
        },
    )
}

@Composable
private fun LettaSliderThumb(colors: SliderColors, enabled: Boolean) {
    val color = if (enabled) colors.thumbColor else colors.disabledThumbColor
    Box(Modifier.size(LettaComponentDimens.sliderThumb).background(color, CircleShape))
}
