package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalPanelBehindBar
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.lerp
import ca.oculair.baken.ui.chat.surface.LocalChatSurfaceImeInsets
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalKeyboardLanding
import ca.oculair.baken.ui.chat.surface.composer.chatbar.isTracking
import ca.oculair.baken.ui.chat.surface.composer.chatbar.keyboardLanding
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.components.field.lettaField
import ca.oculair.baken.ui.components.field.lettaFieldTopLine
import ca.oculair.baken.ui.components.field.rememberLettaField
import ca.oculair.baken.ui.theme.LettaMotionTokens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens

/** The bar's look, at rest or engaged. */
@Immutable
private class TouchBarLook(val elevation: Dp, val color: Color)

/** The bar is engaged while it has focus or something to send; its elevation and fill ease between the two looks. */
@Composable
private fun animatedTouchBarLook(model: ComposerModel, focused: Boolean): TouchBarLook {
    val scheme = MaterialTheme.colorScheme
    val drafted = model.composer.text.isNotBlank() || model.composer.attachments.isNotEmpty()
    val engaged = focused || drafted
    val spec = if (LocalReducedMotion.current) snap() else tween<Dp>(LettaMotionTokens.CHIP_MILLIS)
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
    return TouchBarLook(elevation, color)
}

/** Surface is transparent: draw the two Material container tones at their respective elevations
 * rather than feeding an animated Dp back into composition for each keyboard frame. */
private fun ColorScheme.landingTone(share: Float): Color {
    val low = TouchComposerDimens.restingElevation
    val high = TouchComposerDimens.engagedElevation
    val elevation = lerp(low, high, share)
    return androidx.compose.ui.graphics.lerp(surfaceContainerLow, surfaceContainer, (elevation - low) / (high - low))
}

private fun barTag(surface: BarSurface, touch: Boolean): String = when {
    touch -> ComposerTestTags.TOUCH_BAR
    surface.backToChat -> ComposerTestTags.DOCKED_BAR
    else -> ComposerTestTags.CARD
}

/** The bar's surface, easing from its resting to its engaged look: top corners only, or all four while it is floating. */
@Composable
internal fun TouchBarSurface(
    model: ComposerModel,
    surface: BarSurface,
    menus: BarMenus,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val field = rememberLettaField()
    val state = field.state()
    val touch = touchStyle()
    val landing = if (!touch) null else keyboardLanding(
        field.focused, menus.keepsOpen(model.holdsDraft), LocalChatSurfaceImeInsets.current, LocalReducedMotion.current,
    )
    val tracking = landing.isTracking()
    val look = if (tracking) {
        TouchBarLook(TouchComposerDimens.restingElevation, scheme.surfaceContainerLow)
    } else animatedTouchBarLook(model, menus.keepsOpen(field.focused))
    val padding = TouchComposerDimens.barPadding to TouchComposerDimens.barPadding
    val shape = barShape(surface)
    val page = LocalBarTravel.current ?: { if (surface.placement == BarPlacement.Card) 0f else 1f }
    val panel = LocalPanelBehindBar.current
    Surface(
        // Voice mode's outline follows the bar's shape: the bar runs flush to the screen's sides and
        // bottom, so what shows is a glowing top edge and its rounded corners.
        modifier = Modifier.fillMaxWidth().lettaField(field, state).focusGroup()
            .lettaFieldTopLine(state, { TouchComposerDimens.corner }, landing, tracking)
            .composerOutline(shape, model.uiState).testTag(barTag(surface, touch)),
        shape = shape,
        color = Color.Transparent,
        contentColor = scheme.onSurface,
        tonalElevation = look.elevation,
    ) {
        Column(Modifier.fillMaxWidth().drawBehind {
            val fill = landing?.value?.let { scheme.landingTone(it) } ?: look.color
            // A panel behind the bar is its fill. As the panel folds away the bar takes over, or the canvas would show.
            drawRect(fill, alpha = maxOf(page(), 1f - panel()).coerceIn(0f, 1f))
        }.padding(horizontal = TouchComposerDimens.barPadding)) {
            CompositionLocalProvider(LocalKeyboardLanding provides landing) { TouchBarContent(model, padding, content) }
        }
    }
}
