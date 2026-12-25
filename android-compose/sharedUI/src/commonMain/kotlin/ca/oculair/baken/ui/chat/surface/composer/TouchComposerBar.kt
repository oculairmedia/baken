package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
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
import androidx.compose.ui.unit.lerp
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
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.ChatComposerDimens
import ca.oculair.baken.ui.theme.ChatExpressiveMotion
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LettaMotionTokens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import ca.oculair.baken.ui.theme.chatBottomBarShape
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

/**
 * The Touch bar with what stands above it: the staged images, then the composer's statuses attached
 * to the bar's top edge (all of them: the bar's bottom edge is the screen's; the canvas's bar carries
 * only the error). [leading] goes before the "+" (the canvas bar's way back to the reply). [docked] is
 * the canvas's bar, which keeps the field to its test tag for the docked input.
 */
@Composable
internal fun TouchComposerBar(
    model: ComposerModel,
    onAttachImage: () -> Unit,
    modifier: Modifier = Modifier,
    floating: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
) {
    val statuses = composerStatuses(model, withContextWarning = model.mode != ChatSurfaceMode.Docked)
        .map { it.copy(edge = LettaStatusEdge.Top) }
    var sheetOpen by remember { mutableStateOf(false) }
    val modePicker = remember { TouchModePicker() }
    val baseItems = touchSheetItems(model, onAttachImage, onPermissionMode = { modePicker.open = true })
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val surface = BarSurface(
            placement = if (floating) BarPlacement.Floating else BarPlacement.Flush,
            showCanvas = model.offersOpenCanvas && !touchStyle(),
        )
        val controls = listOf(leading != null, baseItems.isNotEmpty()).count { it }
        val voiceInSlot = touchVoiceModeInSlot(maxWidth, controls, model.dynamicBar)
        val sheetItems = if (voiceInSlot || !hasVoiceMode()) baseItems else baseItems + listOfNotNull(touchVoiceModeSheetItem())
        Column(Modifier.fillMaxWidth().then(touchBarSwipe(model))) {
            TouchAttachments(model)
            LettaAttachedStatusFrame(statuses, shape = chatBottomBarShape(TouchComposerDimens.cornerReach)) {
                TouchBarSurface(model, surface) {
                    val plus = @Composable { TouchPlus(model, sheetItems, modePicker, onOpenSheet = { sheetOpen = true }) }
                    if (model.dynamicBar) {
                        ChatBarRows(model, surface, plus) { TouchTrailingSlot(model, voiceMode = voiceInSlot) }
                        return@TouchBarSurface
                    }
                    leading?.invoke()
                    plus()
                    Box(Modifier.weight(1f).padding(TouchComposerDimens.fieldPadding)) {
                        ComposerTextField(model = model, style = touchFieldStyle(model))
                    }
                    TouchTrailingSlot(model, voiceMode = voiceInSlot)
                }
            }
        }
        if (sheetOpen) TouchComposerActionSheet(items = sheetItems, onDismiss = { sheetOpen = false })
    }
}

/**
 * The voice-mode button rides the trailing slot where the page has voice mode and the field keeps at
 * least [TouchComposerDimens.minFieldWidth] beside it; otherwise it is the "+" sheet's "Voice
 * conversation" row ([touchVoiceModeSheetItem]).
 */
@Composable
private fun touchVoiceModeInSlot(barWidth: Dp, otherControls: Int, dynamic: Boolean): Boolean {
    if (!hasVoiceMode()) return false
    // The other controls (the leading one, the "+"), the voice-mode button and the trailing Send or mic.
    return dynamic || touchFieldWidth(barWidth, otherControls + 2) >= TouchComposerDimens.minFieldWidth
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

/** Swipe the bar up: on the canvas it opens the chat; on the chat page, the canvas (legacy). */
@Composable
private fun touchBarSwipe(model: ComposerModel): Modifier {
    val docked = model.mode == ChatSurfaceMode.Docked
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
    val (gutter, alignment) = if (model.dynamicBar) {
        lettaPageGutter(wide = false) to Alignment.CenterStart
    } else {
        LettaDimens.Space.md to Alignment.Center
    }
    Box(Modifier.padding(horizontal = gutter, vertical = LettaDimens.Space.xs)) {
        ComposerAttachmentStrip(
            attachments = model.composer.attachments,
            onRemove = model.actions::removeAttachment,
            imageAlignment = alignment,
        )
    }
}

/** The canvas's bar keeps the field to its test tag for the docked input. */
private fun touchFieldStyle(model: ComposerModel): ComposerFieldStyle {
    return if (model.mode == ChatSurfaceMode.Docked) TouchFieldStyle.copy(testTag = ComposerTestTags.DOCKED_INPUT) else TouchFieldStyle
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
    val (gutter, padding, shape) = if (!model.dynamicBar) {
        Triple(TouchComposerDimens.horizontalPadding, touchBarPadding(), chatBottomBarShape(look.corner))
    } else {
        val (inset, vertical) = if (touchStyle()) {
            lettaPageGutter(wide = false) to LettaDimens.Space.sm
        } else {
            TouchComposerDimens.horizontalPadding to LettaDimens.Space.xs
        }
        Triple(inset, vertical to vertical, if (surface.placement == BarPlacement.Floating) RoundedCornerShape(look.corner) else chatBottomBarShape(look.corner))
    }
    Surface(
        // Voice mode's outline follows the bar's shape: the bar runs flush to the screen's sides and
        // bottom, so what shows is a glowing top edge and its rounded corners.
        modifier = Modifier.fillMaxWidth().lettaField(field, state).focusGroup()
            .composerOutline(shape, model.uiState).testTag(ComposerTestTags.TOUCH_BAR),
        shape = shape,
        border = lettaFieldBorder(state),
        color = look.color,
        contentColor = scheme.onSurface,
        tonalElevation = look.elevation,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = gutter)) {
            TouchBarContent(model, padding, content)
        }
    }
}

/** The chips' easing: their own duration, or none under reduced motion. */
@Composable
private fun <T> chipSpec(): AnimationSpec<T> {
    return if (LocalReducedMotion.current) snap() else tween(LettaMotionTokens.CHIP_MILLIS)
}

/**
 * Top and bottom padding. Legacy: 24 dp at rest, easing to 12 dp as the keyboard rises (driven by
 * the inset itself, so it tracks the keyboard frame by frame). The bar runs flush to the screen's
 * bottom edge (legacy ChatScreen's bottomInsetDp = 0): the opaque bar sits
 * under the navigation bar, which draws over its bottom padding, instead of growing by the
 * navigation inset and floating its controls ~48 dp up on three-button devices.
 */
@Composable
private fun touchBarPadding(): Pair<Dp, Dp> {
    val imePx = WindowInsets.ime.getBottom(LocalDensity.current)
    val vertical = touchBarVerticalPadding(imePx)
    return vertical to vertical
}

/** The bar's vertical padding for an IME inset of [imePx]: resting, easing to compact as it rises. */
internal fun touchBarVerticalPadding(imePx: Int): Dp {
    val compact = (imePx / TouchComposerDimens.imeInsetForCompactPx).coerceIn(0f, 1f)
    return lerp(TouchComposerDimens.restingVerticalPadding, TouchComposerDimens.compactVerticalPadding, compact)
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
        val direct = items.singleOrNull()?.takeUnless { model.dynamicBar }
        TouchPlusButton(items = items, single = direct, onClick = { direct?.let { if (it.enabled) it.onClick() } ?: onOpenSheet() })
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
    val attach = stringResource(Res.string.composer_attach_image)
    val canvas = stringResource(Res.string.composer_open_canvas)
    val mode = model.composer.permissionMode
        ?.takeIf { model.mode != ChatSurfaceMode.Docked }
        ?.let { permissionModeSheetItem(it, onPermissionMode) }
    val execution = if (model.dynamicBar) executionSheetItem() else null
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
    val keyboard = keyboardOpen()
    val visible = model.dynamicBar || model.streaming || !keyboard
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
            AnimatedVisibility(
                visible = visible,
                enter = touchSlotEnter(),
                exit = touchSlotExit(),
                label = "touchTrailingSlot",
            ) {
                // AnimatedVisibility keeps the same action composed through its exit.
                ComposerActionButton(
                    model,
                    Modifier.testTag(ComposerTestTags.SEND_SLOT),
                    seat = TouchComposerDimens.actionTarget,
                    leadingGap = gap,
                )
            }
        }
    }
}

/** The slot easing in from its end (legacy composerActionEnterTransition: the expressive fast springs). */
@Composable
private fun touchSlotEnter(): EnterTransition {
    if (LocalReducedMotion.current) return fadeIn(snap())
    return fadeIn(ChatExpressiveMotion.fastEffects()) +
        expandHorizontally(ChatExpressiveMotion.fastSpatial(), expandFrom = Alignment.End)
}

@Composable
private fun touchSlotExit(): ExitTransition {
    if (LocalReducedMotion.current) return fadeOut(snap())
    return fadeOut(ChatExpressiveMotion.fastEffects()) +
        scaleOut(ChatExpressiveMotion.fastSpatial(), targetScale = EXIT_SCALE) +
        shrinkHorizontally(ChatExpressiveMotion.fastSpatial(), shrinkTowards = Alignment.End)
}

private const val EXIT_SCALE = 0.76f

/** The call strip while voice mode runs; otherwise the prompt's own row. */
@Composable
private fun TouchBarContent(
    model: ComposerModel,
    padding: Pair<Dp, Dp>,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val voice = LocalVoiceMode.current
    val state = voice?.state?.collectAsState()?.value
    if (voice != null && state?.active == true) {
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
