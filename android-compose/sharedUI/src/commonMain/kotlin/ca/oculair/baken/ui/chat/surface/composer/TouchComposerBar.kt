package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.focusGroup
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement
import ca.oculair.baken.ui.components.field.lettaField
import ca.oculair.baken.ui.components.field.lettaFieldBorder
import ca.oculair.baken.ui.components.field.rememberLettaField
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.Lucide
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_actions_open
import ca.oculair.baken.sharedui.resources.composer_attach_image
import ca.oculair.baken.sharedui.resources.composer_open_canvas
import ca.oculair.baken.sharedui.resources.voice_mode_sheet_row
import ca.oculair.baken.ui.chat.surface.composer.actionseat.ActionSeat
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.haptics.LettaHapticCue
import ca.oculair.baken.ui.haptics.LocalHaptics
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.ChatComposerDimens
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LettaMotionTokens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.draw.drawBehind
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import ca.oculair.baken.ui.theme.lettaPageGutter
import ca.oculair.baken.ui.components.attached.LettaAttachedStatusFrame
import ca.oculair.baken.ui.components.attached.LettaStatusEdge
import org.jetbrains.compose.resources.stringResource

/*
 * letta-mobile-bglj6.1.9: the shared page's composer in the Touch idiom, a port of the legacy
 * Android composer (feature-chat ChatComposer + designsystem LettaInputBar): a flush, full-width
 * bar with only its top corners rounded, a round tonal "+" on the left, the prompt field, and one
 * slot on the right that holds Send
 * once there is something to send, and a red Stop while a run streams. It runs to the bottom edge
 * of the screen: the gesture bar draws over its padding.
 */

internal val TouchFieldStyle = ComposerFieldStyle(
    testTag = ComposerTestTags.INPUT,
    maxHeight = ChatComposerDimens.promptMaxHeight,
    singleLine = false,
    maxLines = 4,
    imeSend = true,
    touchPlaceholder = true,
)

@Composable
internal fun keyboardOpen(): Boolean = WindowInsets.ime.getBottom(LocalDensity.current) > 0

@Composable
internal fun ChatBar(model: ComposerModel, onAttachImage: () -> Unit, modifier: Modifier = Modifier) {
    val surface = model.surface
    var sheetOpen by remember { mutableStateOf(false) }
    val modePicker = remember { TouchModePicker() }
    val base = touchSheetItems(model, onAttachImage) { modePicker.open = true }
    BoxWithConstraints(modifier.fillMaxWidth().then(touchBarSwipe(model))) {
        val voice = !surface.sendOnly && hasVoiceMode()
        val narrow = surface.needsVoiceSheet(maxWidth)
        val items = if (voice && narrow) base + listOfNotNull(touchVoiceModeSheetItem()) else base
        Column(Modifier.fillMaxWidth()) {
            TouchAttachments(model)
            BarStatuses(model)
            Box(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth()) {
                    TouchBarSurface(model, surface) {
                        val plus = @Composable { TouchPlus(model, items, modePicker, onOpenSheet = { sheetOpen = true }) }
                        ChatBarRows(model, surface, plus) { TouchTrailingSlot(model, voice && !narrow) }
                    }
                    if (surface.resizeHandles) {
                        LocalMinimisedBarLayout.current?.handles?.let { Box(Modifier.matchParentSize(), content = it) }
                    }
                }
            }
        }
        if (sheetOpen) TouchComposerActionSheet(items = items, onDismiss = { sheetOpen = false })
    }
}

/** Swipe the bar up: on the canvas it opens the chat; on the chat page, the canvas (legacy). */
@Composable
private fun touchBarSwipe(model: ComposerModel): Modifier {
    val docked = model.surface.backToChat
    val keyboard = keyboardOpen()
    val toCanvas = model.offersOpenCanvas && !model.streaming
    val swipe = if (docked) !keyboard else toCanvas && !keyboard
    return Modifier.swipeUpToCanvas(enabled = swipe) {
        model.onIntent(if (docked) ChatSurfaceIntent.Expand else ChatSurfaceIntent.OpenCanvas)
    }
}

/** The staged images, above the bar. */
@Composable
private fun TouchAttachments(model: ComposerModel) {
    if (model.composer.attachments.isEmpty()) return
    val (gutter, alignment) = lettaPageGutter(wide = false) to Alignment.CenterStart
    Box(Modifier.padding(horizontal = gutter, vertical = LettaDimens.Space.xs)) {
        ComposerAttachmentStrip(
            attachments = model.composer.attachments,
            onRemove = model.actions::removeAttachment,
            imageAlignment = alignment,
        )
    }
}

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

/** The bar's surface, easing from its resting to its engaged look: top corners only, or all four while it is floating. */
@Composable
private fun TouchBarSurface(
    model: ComposerModel,
    surface: BarSurface,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val field = rememberLettaField()
    val state = field.state()
    val look = animatedTouchBarLook(model, field.focused)
    val gutter = if (touchStyle()) lettaPageGutter(wide = false) else TouchComposerDimens.horizontalPadding
    val vertical = if (touchStyle()) LettaDimens.Space.sm else LettaDimens.Space.xs
    val padding = vertical to vertical
    val shape = barShape(surface, look.corner)
    val page = LocalBarTravel.current ?: { if (surface.placement == BarPlacement.Card) 0f else 1f }
    val tag = when {
        touchStyle() -> ComposerTestTags.TOUCH_BAR
        surface.backToChat -> ComposerTestTags.DOCKED_BAR
        else -> ComposerTestTags.CARD
    }
    Surface(
        // Voice mode's outline follows the bar's shape: the bar runs flush to the screen's sides and
        // bottom, so what shows is a glowing top edge and its rounded corners.
        modifier = Modifier.fillMaxWidth().lettaField(field, state).focusGroup()
            .composerOutline(shape, model.uiState).testTag(tag),
        shape = shape,
        border = lettaFieldBorder(state),
        color = Color.Transparent,
        contentColor = scheme.onSurface,
        tonalElevation = look.elevation,
    ) {
        Column(Modifier.fillMaxWidth().drawBehind { drawRect(look.color, alpha = page()) }.padding(horizontal = gutter)) {
            TouchBarContent(model, padding, content)
        }
    }
}

/** The chips' easing: their own duration, or none under reduced motion. */
@Composable
private fun <T> chipSpec(): AnimationSpec<T> {
    return if (LocalReducedMotion.current) snap() else tween(LettaMotionTokens.CHIP_MILLIS)
}

/** Whether the modes' popover the "+" sheet's mode row opens is showing. */
@Stable
private class TouchModePicker {
    var open: Boolean by mutableStateOf(false)
}

/**
 * The "+" with the modes' popover the sheet's mode row opens, above the "+" it came from. With one
 * item the "+" does that item directly (when it can act); with more it opens the sheet.
 */
@Composable
private fun TouchPlus(model: ComposerModel, items: List<TouchSheetItem>, modePicker: TouchModePicker, onOpenSheet: () -> Unit) {
    Box {
        val single = items.singleOrNull()
        TouchPlusButton(items, single) { single?.let { if (it.enabled) it.onClick() } ?: onOpenSheet() }
        model.composer.permissionMode?.let { state ->
            ComposerPermissionModePicker(state, modePicker.open, model.actions::setPermissionMode, onDismiss = { modePicker.open = false })
        }
    }
}

/**
 * The round tonal "+": the action sheet, or (with one thing to do) that thing directly. It is
 * announced as what it does: "Add to message" when it opens the sheet,
 * the single item's own label ("Attach image") when it does that directly, as legacy.
 */
@Composable
private fun TouchPlusButton(items: List<TouchSheetItem>, single: TouchSheetItem?, onClick: () -> Unit) {
    if (items.isEmpty()) return
    val description = single?.label ?: stringResource(Res.string.composer_actions_open)
    val haptics = LocalHaptics.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val reducedMotion = LocalReducedMotion.current
    val scale by animateFloatAsState(
        if (pressed && !reducedMotion) TouchComposerDimens.pressedScale else 1f,
        chipSpec(),
        label = "touchPlusScale",
    )
    Box(
        modifier = Modifier
            .size(TouchComposerDimens.actionTarget)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Button) {
                haptics.play(LettaHapticCue.ContextClick)
                onClick()
            }
            .testTag(ComposerTestTags.TOUCH_PLUS),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.size(TouchComposerDimens.attachButton).graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    LettaIcons.Add,
                    contentDescription = description,
                    modifier = Modifier.size(TouchComposerDimens.attachIcon),
                )
            }
        }
    }
}

/**
 * What the "+" offers: attach an image; open the canvas where the page has one to open; and on the
 * full page (not the compact dock), the permission mode, which the Touch bar has no control row for.
 */
@Composable
private fun touchSheetItems(model: ComposerModel, onAttachImage: () -> Unit, onPermissionMode: () -> Unit): List<TouchSheetItem> {
    if (model.surface.sendOnly) return emptyList()
    val attach = stringResource(Res.string.composer_attach_image)
    val canvas = stringResource(Res.string.composer_open_canvas)
    val mode = model.composer.permissionMode
        ?.takeIf { model.surface.permissionMode }
        ?.let { permissionModeSheetItem(it, onPermissionMode) }
    val execution = executionSheetItem()
    return buildList {
        execution?.let(::add)
        if (model.capabilities.attachImages) add(TouchSheetItem(attach, LettaIcons.Add, onAttachImage))
        if (model.offersOpenCanvas) add(TouchSheetItem(canvas, LettaIcons.Edit, onClick = { model.onIntent(ChatSurfaceIntent.OpenCanvas) }))
        mode?.let(::add)
    }
}

/** The trailing voice-mode control and animated Send / Stop slot. */
@Composable
private fun TouchTrailingSlot(model: ComposerModel, voiceMode: Boolean) {
    // The gap before the slot rides inside it, so it comes and goes with Send or Stop.
    val gap = if (voiceMode) TouchComposerDimens.itemSpacing else 0.dp
    ActionSeat {
        Row(
            modifier = Modifier.testTag(ComposerTestTags.TRAILING_ACTIONS),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (voiceMode) {
                ComposerVoiceModeButton(
                    size = TouchComposerDimens.actionTarget,
                    iconSize = TouchComposerDimens.actionIcon,
                    replacesStop = !model.composer.hasPayload,
                )
        }
            ComposerActionButton(
                model,
                Modifier.testTag(ComposerTestTags.SEND_SLOT),
                seat = TouchComposerDimens.actionTarget,
                leadingGap = gap,
                )
        }
    }
}

/** The call strip while voice mode runs; otherwise the prompt's own row. */
@Composable
private fun TouchBarContent(
    model: ComposerModel,
    padding: Pair<Dp, Dp>,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val voice = LocalVoiceMode.current
    val state = voice?.state?.collectAsState()?.value
    if (!model.surface.sendOnly && voice != null && state?.active == true) {
        val reply = remember(model.uiState.messages) { latestReplyText(model.uiState) }
        return TouchVoiceStrip(voice, state, reply, content)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = padding.first, bottom = padding.second),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(TouchComposerDimens.itemSpacing),
        content = content,
    )
}

/**
 * The prompt field's own width in a Touch bar [barWidth] wide with [controls] action targets beside
 * it (the leading control, the "+", the voice-mode button, the trailing Send or mic), each one target
 * and one item gap wide, less the bar's side padding and the field's inner padding.
 */
internal fun touchFieldWidth(barWidth: Dp, controls: Int): Dp =
    barWidth - TouchComposerDimens.horizontalPadding * 2 -
        (TouchComposerDimens.actionTarget + TouchComposerDimens.itemSpacing) * controls -
        TouchComposerDimens.fieldPadding * 2

/** Voice mode as a row of the "+" sheet, for a bar too narrow to give it a trailing target. */
@Composable
private fun touchVoiceModeSheetItem(): TouchSheetItem? {
    val voice = LocalVoiceMode.current ?: return null
    return TouchSheetItem(stringResource(Res.string.voice_mode_sheet_row), Lucide.AudioLines, onClick = voice::press)
}

private fun BarSurface.needsVoiceSheet(width: Dp): Boolean =
    backToChat && touchFieldWidth(width, 4) < TouchComposerDimens.minFieldWidth

@Composable
private fun barShape(surface: BarSurface, radius: Dp): Shape {
    val travel = LocalBarTravel.current
    val flush = barPlacement(null, false) == BarPlacement.Flush
    return remember(radius, flush, travel, surface.placement) {
        object : Shape {
            override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
                val page = travel?.invoke() ?: if (surface.placement == BarPlacement.Flush) 1f else 0f
                val foot = if (flush) radius * (1f - page) else radius
                return RoundedCornerShape(radius, radius, foot, foot).createOutline(size, layoutDirection, density)
            }
        }
    }
}

@Composable
private fun BarStatuses(model: ComposerModel) {
    val surface = model.surface
    val travel = LocalBarTravel.current
    val showWarning by remember(travel, surface.backToChat) {
        androidx.compose.runtime.derivedStateOf { travel?.let { it() > 0f } ?: !surface.backToChat }
    }
    val statuses = composerStatuses(model, withContextWarning = showWarning)
        .map { it.copy(edge = LettaStatusEdge.Top) }
    val shape = barShape(surface, TouchComposerDimens.cornerReach)
    for (status in statuses) {
        val warning = status.notice.contentTag == ComposerTestTags.CONTEXT_WARNING
        val motion = if (warning) Modifier.pageContribution(surface) else Modifier
        LettaAttachedStatusFrame(listOf(status), shape, motion) {}
    }
}
