package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.unit.lerp
import ca.oculair.baken.ui.chat.surface.composer.chatbar.isTracking
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalKeyboardLanding
import ca.oculair.baken.ui.chat.surface.composer.chatbar.keyboardLanding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import ca.oculair.baken.ui.chat.surface.LocalChatSurfaceImeInsets
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.components.field.lettaField
import ca.oculair.baken.ui.components.field.lettaFieldBorder
import ca.oculair.baken.ui.components.field.lettaFieldTopLine
import ca.oculair.baken.ui.components.field.rememberLettaField
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LettaMotionTokens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import ca.oculair.baken.ui.theme.lettaPageGutter

/** The bar's look, at rest or engaged. */
@Immutable
private class TouchBarLook(val corner: Dp, val elevation: Dp, val color: Color)

/** The bar is engaged while it has focus or something to send; its corners, elevation and fill ease between the two looks. */
@Composable
private fun animatedTouchBarLook(model: ComposerModel, focused: Boolean): TouchBarLook {
    val scheme = MaterialTheme.colorScheme
    val drafted = model.composer.text.isNotBlank() || model.composer.attachments.isNotEmpty()
    val engaged = focused || drafted
    val spec = if (LocalReducedMotion.current) snap() else tween<Dp>(LettaMotionTokens.CHIP_MILLIS)
    val corner by animateDpAsState(
        if (engaged) TouchComposerDimens.engagedCorner else TouchComposerDimens.restingCorner,
        spec,
        label = "touchBarCorner",
    )
    val elevation by animateDpAsState(
        if (engaged) TouchComposerDimens.engagedElevation else TouchComposerDimens.restingElevation,
        spec,
        label = "touchBarElevation",
    )
    val color by animateColorAsState(
        if (engaged) scheme.surfaceContainer else scheme.surfaceContainerLow,
        chipSpec(),
        label = "touchBarColor",
    )
    return TouchBarLook(corner, elevation, color)
}

/** Surface is transparent: draw the two Material container tones at their respective elevations
 * rather than feeding an animated Dp back into composition for each keyboard frame. */
private fun ColorScheme.landingTone(share: Float): Color {
    val low = TouchComposerDimens.restingElevation
    val high = TouchComposerDimens.engagedElevation
    val elevation = lerp(low, high, share)
    return androidx.compose.ui.graphics.lerp(surfaceContainerLow, surfaceContainer, (elevation - low) / (high - low))
}

/** What the bar's surface takes from the host: its padding, its tag, and whether its outline runs all the way round. */
@Immutable
private class BarIdiom(val gutter: Dp, val vertical: Dp, val ringed: Boolean, val tag: String)

/** Touch never rings the bar: its highlight stays on the top edge ([lettaFieldTopLine]). */
@Composable
private fun barIdiom(surface: BarSurface): BarIdiom {
    if (touchStyle()) return BarIdiom(lettaPageGutter(wide = false), LettaDimens.Space.sm, ringed = false, ComposerTestTags.TOUCH_BAR)
    val tag = if (surface.backToChat) ComposerTestTags.DOCKED_BAR else ComposerTestTags.CARD
    return BarIdiom(TouchComposerDimens.horizontalPadding, LettaDimens.Space.xs, ringed = true, tag)
}

/** The bar's surface, easing from its resting to its engaged look: top corners only, or all four while it is floating. */
@Composable
internal fun TouchBarSurface(
    model: ComposerModel,
    surface: BarSurface,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val field = rememberLettaField()
    val state = field.state()
    val idiom = barIdiom(surface)
    val landing = if (!touchStyle()) null else keyboardLanding(
        field.focused, model.holdsDraft, LocalChatSurfaceImeInsets.current, LocalReducedMotion.current,
    )
    val tracking = landing.isTracking()
    val look = if (tracking) {
        TouchBarLook(TouchComposerDimens.restingCorner, TouchComposerDimens.restingElevation, scheme.surfaceContainerLow)
    } else animatedTouchBarLook(model, field.focused)
    val radius = {
        landing?.value?.let { lerp(TouchComposerDimens.restingCorner, TouchComposerDimens.engagedCorner, it) } ?: look.corner
    }
    val padding = idiom.vertical to idiom.vertical
    val shape = barShape(surface, radius)
    val page = LocalBarTravel.current ?: { if (surface.placement == BarPlacement.Card) 0f else 1f }
    Surface(
        // Voice mode's outline follows the bar's shape: the bar runs flush to the screen's sides and
        // bottom, so what shows is a glowing top edge and its rounded corners.
        modifier = Modifier.fillMaxWidth().lettaField(field, state).focusGroup()
            .then(if (idiom.ringed) Modifier else Modifier.lettaFieldTopLine(state, radius, landing, tracking))
            .composerOutline(shape, model.uiState).testTag(idiom.tag),
        shape = shape,
        border = if (idiom.ringed) lettaFieldBorder(state) else null,
        color = Color.Transparent,
        contentColor = scheme.onSurface,
        tonalElevation = look.elevation,
    ) {
        Column(Modifier.fillMaxWidth().drawBehind {
            val fill = landing?.value?.let { scheme.landingTone(it) } ?: look.color
            drawRect(fill, alpha = page())
        }.padding(horizontal = idiom.gutter)) {
            CompositionLocalProvider(LocalKeyboardLanding provides landing) { TouchBarContent(model, padding, content) }
        }
    }
}

@Composable
internal fun barShape(surface: BarSurface, radius: Dp): Shape = barShape(surface) { radius }

@Composable
private fun barShape(surface: BarSurface, corner: () -> Dp): Shape {
    val travel = LocalBarTravel.current
    val flush = barPlacement(null, false) == BarPlacement.Flush
    return remember(corner, flush, travel, surface.placement) {
        object : Shape {
            override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
                val page = travel?.invoke() ?: if (surface.placement == BarPlacement.Flush) 1f else 0f
                val radius = corner()
                val foot = if (flush) radius * (1f - page) else radius
                return RoundedCornerShape(radius, radius, foot, foot).createOutline(size, layoutDirection, density)
            }
        }
    }
}
