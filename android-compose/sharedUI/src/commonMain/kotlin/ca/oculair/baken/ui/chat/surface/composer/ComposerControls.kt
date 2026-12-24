package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.animation.animateColorAsState
import ca.oculair.baken.ui.chat.surface.composer.actionseat.LocalActionSeatGuard
import ca.oculair.baken.ui.chat.surface.composer.actionseat.SeatDraft
import ca.oculair.baken.ui.chat.surface.composer.actionseat.TrackStopOffer
import ca.oculair.baken.ui.theme.LocalReducedMotion
import androidx.compose.animation.scaleOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.core.snap
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize2
import com.composables.icons.lucide.Minimize2
import com.composables.icons.lucide.Palette
import com.composables.icons.lucide.Square
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.chat_surface_show_canvas
import ca.oculair.baken.sharedui.resources.composer_attach
import ca.oculair.baken.sharedui.resources.composer_attach_images
import ca.oculair.baken.sharedui.resources.composer_expand
import ca.oculair.baken.sharedui.resources.composer_open_canvas
import ca.oculair.baken.sharedui.resources.composer_send
import ca.oculair.baken.sharedui.resources.composer_stop
import ca.oculair.baken.sharedui.resources.composer_stopping
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.haptics.LettaHapticCue
import ca.oculair.baken.ui.haptics.LocalHaptics
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.ui.components.LettaPopupMenu
import ca.oculair.baken.ui.context.ModelPickerHost
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.ChatComposerDimens
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LettaMotionTokens
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.ui.components.foundation.LettaClickTarget
import ca.oculair.baken.ui.components.foundation.lettaClickable

/**
 * The prompt card's control row: the plus (attach / open canvas), the one model control (model and
 * effort, [ComposerModelControl]), the context chip (unless it rides the line under the card, see
 * [ComposerModel.contextInHintFooter]). The permission mode is not
 * here: it is the quiet line under the card ([ComposerUnderCardLine]).
 * Below [ChatComposerDimens.controlsWrapBreakpoint] the context chip wraps to a second row so the
 * primary controls stay reachable. Lifted from desktop's ComposerControlRow.
 */
@Composable
internal fun ComposerControlRow(model: ComposerModel, onAttachImage: () -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().testTag(ComposerTestTags.CONTROLS)) {
        val narrow = maxWidth < ChatComposerDimens.controlsWrapBreakpoint
        val usage = model.composer.contextUsage.takeUnless { model.contextInHintFooter }
        Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
            ControlsRow {
                if (model.offersOpenCanvas) ComposerShowCanvasButton(onShowCanvas = { model.onIntent(ChatSurfaceIntent.OpenCanvas) })
                ComposerPlusButton(model, onAttachImage)
                // The chips take what is left and clip their labels.
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (model.showModel) model.composer.model?.let { ComposerModelControl(it, model.host) }
                    if (!narrow) usage?.let { ComposerContextIndicator(it) }
                }
            }
            if (narrow && usage != null) WrappedControlsRow { ComposerContextIndicator(usage) }
        }
        // The one model picker: the control, `/models` and a run error's "Switch model" open it.
        ComposerModelPickerHost(model)
    }
}

@Composable
internal fun ComposerModelPickerHost(model: ComposerModel) {
    model.host.modelPicker?.let { picker ->
        ModelPickerHost(
            picker,
            selectedValue = model.composer.model?.currentHandle,
            effort = composerEffortSection(model.composer.model, model.actions),
        )
    }
}

/** The narrow card's second row: chips that flow onto another line rather than overflow. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WrappedControlsRow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        content()
    }
}

@Composable
private fun ControlsRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * The plus. With one thing to do (attach) it does it; with more (attach, open canvas) it opens
 * a small menu. Replaces Android's action sheet and desktop's plus menu with one control.
 */
@Composable
internal fun ComposerPlusButton(model: ComposerModel, onAttachImage: () -> Unit) {
    val items = composerPlusItems(model, onAttachImage)
    if (items.isEmpty()) return
    var menuOpen by remember { mutableStateOf(false) }
    val single = items.singleOrNull()
    Box {
        ComposerIconButton(
            icon = LettaIcons.Add,
            contentDescription = stringResource(Res.string.composer_attach),
            onClick = { if (single != null) single.onClick() else menuOpen = true },
        )
        LettaPopupMenu(expanded = menuOpen, onDismiss = { menuOpen = false }, items = items)
    }
}

@Composable
private fun composerPlusItems(model: ComposerModel, onAttachImage: () -> Unit): List<LettaMenuItem> {
    val attachLabel = stringResource(Res.string.composer_attach_images)
    val canvasLabel = stringResource(Res.string.composer_open_canvas)
    return buildList {
        if (model.capabilities.attachImages) {
            add(LettaMenuItem(label = attachLabel, icon = Lucide.Image, onClick = onAttachImage))
        }
        if (model.offersOpenCanvas) {
            add(LettaMenuItem(label = canvasLabel, icon = Lucide.Palette, onClick = { model.onIntent(ChatSurfaceIntent.OpenCanvas) }))
        }
    }
}

@Composable
internal fun ComposerIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(LettaDimens.Control.iconButton)
            .clip(CircleShape)
            .lettaClickable(role = Role.Button, onClickLabel = contentDescription, target = LettaClickTarget.Inline, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(LettaDimens.Control.icon),
            // onSurface, not onSurfaceVariant: this is an action, and on the composer's own
            // container the muted role sank into it.
            tint = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** The docked bar's expand affordance: opens the full chat page. */
@Composable
internal fun ComposerExpandButton(onExpand: () -> Unit) {
    ComposerIconButton(
        icon = Lucide.Maximize2,
        contentDescription = stringResource(Res.string.composer_expand),
        onClick = onExpand,
        modifier = Modifier.testTag(ComposerTestTags.EXPAND),
    )
}

/**
 * The full page's way back to the canvas, where the docked bar keeps its expand control:
 * Minimize2 here, Maximize2 there, so the pair reads as one toggle. Raises
 * [ChatSurfaceIntent.OpenCanvas], like the swipe up and the plus menu's item.
 */
@Composable
internal fun ComposerShowCanvasButton(onShowCanvas: () -> Unit) {
    ComposerIconButton(
        icon = Lucide.Minimize2,
        contentDescription = stringResource(Res.string.chat_surface_show_canvas),
        onClick = onShowCanvas,
        modifier = Modifier.testTag(ComposerTestTags.SHOW_CANVAS),
    )
}

/**
 * Send, or Stop while a run streams with nothing to queue: the one send button of every composer
 * (the pointer card, the Touch bar, Home's prompt bar). Send only shows once there is something to
 * send (text or an image). It takes no room until then, so what sits before it in the trailing row
 * (the voice button) rests flush at the end; when Send arrives it fades and grows in at the end while
 * its seat widens and pushes that neighbour left, on the chips' timing, and leaves the same way. Under
 * reduced motion both are a plain cut. [leadingGap] is the gap to that neighbour, inside the seat so it
 * comes and goes with Send; [seat] is the square Send centres in (the Touch bar's larger touch target).
 * Stop always shows while it applies. A pending stop reads "stopping"; a press within
 * [INTERRUPT_COOLDOWN_MS] of the last accepted Stop is ignored ([InterruptCooldown]), and a second press
 * after that is the owner's local force-clear. A send plays the launch cue and a stop a plain confirm on hosts with haptics.
 */
@Composable
internal fun ComposerActionButton(
    model: ComposerModel,
    modifier: Modifier = Modifier,
    seat: Dp = LettaDimens.Control.actionButton,
    leadingGap: Dp = 0.dp,
) {
    val stops = model.decisions.action != ComposerAction.Send
    Box {
        AnimatedVisibility(
            visible = stops || model.composer.hasPayload,
            enter = actionButtonEnter(),
            exit = actionButtonExit(),
            label = "composerActionShown",
        ) {
            // [modifier] (a seat tag) goes on the seat itself, after the gap: the square Send centres in.
            Box(Modifier.padding(start = leadingGap).then(modifier).size(seat), contentAlignment = Alignment.Center) {
                ComposerActionSurface(model, stops)
            }
        }
    }
}

@Composable
private fun ComposerActionSurface(model: ComposerModel, stops: Boolean) {
    if (stops) TrackDrawnStop(model)
    val enabled = stops || model.decisions.sendEnabled
    val colors = actionButtonColors(stops = stops, enabled = enabled)
    val scale by animateFloatAsState(
        targetValue = if (enabled) 1f else DisabledActionScale,
        animationSpec = tween(durationMillis = LettaMotionTokens.CHIP_MILLIS),
        label = "composerActionScale",
    )
    Surface(
        onClick = rememberActionPress(model, stops),
        enabled = enabled && model.decisions.action != ComposerAction.Stopping,
        modifier = Modifier
            .size(LettaDimens.Control.actionButton)
            .testTag(if (stops) ComposerTestTags.STOP else ComposerTestTags.SEND)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        shape = CircleShape,
        color = colors.first,
        contentColor = colors.second,
    ) {
        Box(contentAlignment = Alignment.Center) {
            ComposerActionIcon(stops = stops, stopping = model.decisions.stopping)
        }
    }
}

/**
 * What a press of the action button does: the cue, then [ComposerModel.runAction]. A Stop inside the
 * cooldown of the last one is a double-tap: ignored, not a second abort.
 */
@Composable
private fun rememberActionPress(model: ComposerModel, stops: Boolean): () -> Unit {
    val seat = LocalActionSeatGuard.current
    val haptics = LocalHaptics.current
    val interruptCooldown = remember { InterruptCooldown() }
    if (model.decisions.action == ComposerAction.Stopping) return {}
    val offer = model.decisions.offer.takeIf { stops }
    TrackStopOffer(offer)
    val legacyStop = stops && offer == null
    val draftKey = SeatDraft(model.composer.text, model.composer.attachments).takeUnless { stops }
    return press@{
        if (seat?.blocksPress(offer, draftKey) == true) return@press
        if (!legacyStop || interruptCooldown.admit()) {
            haptics.play(if (stops) LettaHapticCue.Confirm else LettaHapticCue.SendLaunch)
            model.runAction()
        }
    }
}

@Composable
private fun TrackDrawnStop(model: ComposerModel) {
    val seat = LocalActionSeatGuard.current ?: return
    SideEffect { seat.stopDrawn(SeatDraft(model.composer.text, model.composer.attachments)) }
    DisposableEffect(seat) {
        onDispose { seat.stopGone() }
    }
}

@Composable
private fun ComposerActionIcon(stops: Boolean, stopping: Boolean) {
    Icon(
        imageVector = if (stops) Lucide.Square else Lucide.ArrowUp,
        contentDescription = actionDescription(stops, stopping),
        modifier = Modifier.size(if (stops) LettaDimens.Control.iconSm else LettaDimens.Control.icon),
    )
}

/**
 * Send's arrival: a fade and a small grow while its seat widens from the end, all on the chips'
 * timing; a plain cut (no fade, no widening) under reduced motion.
 */
@Composable
private fun actionButtonEnter(): EnterTransition {
    if (LocalReducedMotion.current) return fadeIn(snap())
    return fadeIn(tween(LettaMotionTokens.CHIP_MILLIS)) +
        scaleIn(tween(LettaMotionTokens.CHIP_MILLIS), initialScale = HiddenActionScale) +
        expandHorizontally(tween(LettaMotionTokens.CHIP_MILLIS), expandFrom = Alignment.End)
}

@Composable
private fun actionButtonExit(): ExitTransition {
    if (LocalReducedMotion.current) return fadeOut(snap())
    return fadeOut(tween(LettaMotionTokens.CHIP_MILLIS)) +
        scaleOut(tween(LettaMotionTokens.CHIP_MILLIS), targetScale = HiddenActionScale) +
        shrinkHorizontally(tween(LettaMotionTokens.CHIP_MILLIS), shrinkTowards = Alignment.End)
}

private const val HiddenActionScale = 0.76f

private const val DisabledActionScale = 0.9f

@Composable
private fun actionDescription(stops: Boolean, stopping: Boolean): String = when {
    stopping -> stringResource(Res.string.composer_stopping)
    stops -> stringResource(Res.string.composer_stop)
    else -> stringResource(Res.string.composer_send)
}

/** Container and content colours; animated so Send lights up as the draft becomes sendable. */
@Composable
private fun actionButtonColors(stops: Boolean, enabled: Boolean): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    val container = when {
        stops -> scheme.errorContainer
        enabled -> scheme.primary
        else -> scheme.surfaceContainerHigh
    }
    // Not a halved alpha when disabled: onSurfaceVariant is already the muted role.
    val content = when {
        stops -> scheme.onErrorContainer
        enabled -> scheme.onPrimary
        else -> scheme.onSurfaceVariant
    }
    val spec = tween<Color>(durationMillis = LettaMotionTokens.CHIP_MILLIS)
    val animatedContainer by animateColorAsState(container, spec, label = "composerActionContainer")
    val animatedContent by animateColorAsState(content, spec, label = "composerActionContent")
    return animatedContainer to animatedContent
}
