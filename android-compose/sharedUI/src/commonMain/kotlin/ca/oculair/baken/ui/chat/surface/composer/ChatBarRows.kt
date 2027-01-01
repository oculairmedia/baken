package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.chat.surface.LocalChatSurfaceImeInsets
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ChatBarLayout
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ChatBarPart
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ChatBarShift
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ChatBarSpacing
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalKeyboardLanding
import ca.oculair.baken.ui.chat.surface.composer.chatbar.growIn
import ca.oculair.baken.ui.chat.surface.composer.chatbar.isTracking
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.theme.ChatExpressiveMotion
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import ca.oculair.baken.ui.theme.shape.cornerInset
import kotlinx.coroutines.flow.dropWhile

/**
 * Dragging the messages puts an empty bar back to rest and closes the keyboard; a bar with something in it stays open.
 * Only a finger on the list counts: following a reply, paging and the keyboard moving the list are not drags. The wheel
 * has [RestWhenTheReaderScrolls].
 */
@Composable
private fun RestWhenTheReaderDrags(empty: Boolean, card: Boolean) {
    val handoff = LocalComposerFocusHandoff.current ?: return
    val timeline = if (card) handoff.cardTimeline ?: handoff.timeline ?: return else handoff.timeline ?: return
    val focus = LocalFocusManager.current
    val mayRest by rememberUpdatedState(empty)
    LaunchedEffect(timeline, focus) {
        timeline.interactions.collect { if (it is DragInteraction.Start && mayRest) focus.clearFocus() }
    }
}

/**
 * Closing the keyboard over an empty bar means the person is done with it, so the bar rests. Only a keyboard that was up
 * and is gone counts: one that never came (a hardware keyboard) or changes its height leaves the bar open.
 */
@Composable
private fun RestWhenTheKeyboardCloses(empty: Boolean) {
    val keyboard = rememberUpdatedState(LocalChatSurfaceImeInsets.current ?: WindowInsets.ime)
    val density = LocalDensity.current
    val focus = LocalFocusManager.current
    val mayRest by rememberUpdatedState(empty)
    LaunchedEffect(density, focus) {
        snapshotFlow { keyboard.value.getBottom(density) > 0 }
            .dropWhile { up -> !up }
            .collect { up -> if (!up && mayRest) focus.clearFocus() }
    }
}

/**
 * The wheel over the messages rests an empty bar too, but keeps the prompt's focus: there is no keyboard to close, and
 * the next key still goes into the prompt, which opens the bar again.
 */
@Composable
private fun RestWhenTheReaderScrolls(empty: Boolean, onRest: () -> Unit) {
    val handoff = LocalComposerFocusHandoff.current ?: return
    val mayRest by rememberUpdatedState(empty)
    val rest by rememberUpdatedState(onRest)
    LaunchedEffect(handoff) { handoff.readerScrolls.collect { if (mayRest) rest() } }
}

/**
 * A press on a prompt that kept its focus while the bar rested opens the bar again. An unfocused prompt opens by its
 * focus instead: opening on the press would move the field away before the tap ends.
 */
private fun Modifier.reopensOnPress(focused: () -> Boolean, open: () -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (!focused()) return@awaitEachGesture
        // The field consumes the release to place its caret, so a consumed one counts as well.
        do {
            val event = awaitPointerEvent(PointerEventPass.Final)
        } while (event.changes.any { it.pressed })
        open()
    }
}

private val BarSpacing = ChatBarSpacing(
    line = LettaDimens.Space.sm,
    // The first line's own leading already sets the text as far from the top as the controls are from the bottom.
    above = 0.dp,
    besideText = LettaDimens.Space.sm,
    start = textStart(),
    padding = TouchComposerDimens.barPadding,
)

/** Where the open bar's text starts: on the content line, and its letters never nearer to the corner's curve than a gap. */
private fun textStart(): Dp {
    // The letters of a line start about this far below the top of its box.
    val across = TouchComposerDimens.barPadding + LettaDimens.Space.sm
    return maxOf(TouchComposerDimens.contentLine, cornerInset(TouchComposerDimens.corner, across, gap = LettaDimens.Space.md))
}

/** A bare glyph at either end stands on the content line; a filled control keeps its even distance to the corner. */
@Composable
private fun chatBarShift(model: ComposerModel, page: () -> Float): ChatBarShift {
    val canvas = !mobileBar() && model.host.openCanvas != null
    val filledLast = model.decisions.action != ComposerAction.Send || model.composer.hasPayload
    val last = animateDpAsState(if (filledLast) 0.dp else TouchComposerDimens.glyphShift, chipSpec(), label = "chatBarTrailing")
    return remember(canvas, page, last) {
        ChatBarShift(
            leading = { TouchComposerDimens.glyphShift * if (canvas) 1f else 1f - page() },
            trailing = { last.value },
        )
    }
}

/** Something is typed or attached: such a bar never goes back to rest by itself. */
internal val ComposerModel.holdsDraft: Boolean get() = composer.text.isNotEmpty() || composer.hasPayload

private fun Boolean.toProgress() = if (this) 1f else 0f

/** 0 at rest, 1 expanded, and on the way in between; reduced motion jumps. */
@Composable
private fun chatBarProgress(expanded: Boolean): State<Float> {
    val landing = LocalKeyboardLanding.current
    val tracking = landing.isTracking()
    val fallback = if (tracking) rememberUpdatedState(expanded.toProgress()) else springProgress(expanded)
    return remember(landing, fallback) { derivedStateOf { landing?.value ?: fallback.value } }
}

@Composable
private fun springProgress(expanded: Boolean): State<Float> = animateFloatAsState(
    expanded.toProgress(),
    if (LocalReducedMotion.current) snap() else ChatExpressiveMotion.defaultSpatial(),
    label = "chatBarProgress",
)

/**
 * One bar in two shapes. Every part exists once, so the field keeps its IME session, and between rest and expanded the
 * parts travel ([ChatBarLayout]) instead of being swapped.
 */
@Composable
internal fun ChatBarRows(
    model: ComposerModel,
    surface: BarSurface,
    menus: BarMenus,
    plus: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    ComposerModelPickerHost(model)
    val touch = touchStyle()
    var focused by remember { mutableStateOf(false) }
    var holdsFocus by remember { mutableStateOf(false) }
    // A click through the desktop voice card still focuses the editor. Do not grow an
    // empty editor underneath the active call; typing a draft still opens it normally.
    val voice = ca.oculair.baken.ui.chat.voice.LocalVoiceMode.current
    val expanded = menus.keepsOpen(focused || model.holdsDraft)
    val progress = chatBarProgress(expanded)
    // Stays through the way back, so it can shrink out; the boolean changes only at the two ends.
    val showsMode by remember(progress) { derivedStateOf { progress.value > 0f } }
    RestWhenTheReaderDrags(!model.holdsDraft, surface.backToChat)
    RestWhenTheReaderScrolls(!model.holdsDraft) { focused = false }
    val open by rememberUpdatedState { focused = touch || voice?.state?.value?.active != true }
    if (touch) RestWhenTheKeyboardCloses(empty = !model.holdsDraft)
    val travel = LocalBarTravel.current
    val page = travel ?: standalonePage(surface.backToChat)
    ChatBarLayout(
        progress = { progress.value },
        spacing = BarSpacing,
        shift = chatBarShift(model, page),
        modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.hasFocus) focused = false }.focusGroup(),
    ) {
        if (expanded) Box(Modifier.layoutId(ChatBarPart.Controls).testTag(ComposerTestTags.CONTROLS))
        Row(Modifier.layoutId(ChatBarPart.Leading).testTag("composer-leading"), verticalAlignment = Alignment.CenterVertically) {
            LeadingPlace(model, page)
            plus()
        }
        Box(Modifier.layoutId(ChatBarPart.Field)) {
            ComposerTextField(
                model,
                dockedFieldStyle(
                    TouchFieldStyle.copy(
                        imeSend = touch,
                        maxLines = surface.maxLines,
                        testTag = if (surface.backToChat) ComposerTestTags.DOCKED_INPUT else ComposerTestTags.INPUT,
                    ),
                    surface.fieldHeight,
                    page = page,
                ),
                Modifier.reopensOnPress({ holdsFocus }) { open() }.onFocusChanged {
                    holdsFocus = it.isFocused
                    if (it.isFocused) open()
                },
            )
        }
        model.composer.permissionMode?.takeIf { expanded || showsMode }?.let { mode ->
            // The same seat as its neighbours, so every glyph in the row is equally far from the next.
            Box(
                Modifier.layoutId(ChatBarPart.Mode).size(TouchComposerDimens.actionTarget)
                    .graphicsLayer { growIn(progress.value * page()) },
                contentAlignment = Alignment.Center,
            ) {
                if (surface.permissionMode || travel != null) {
                    ComposerPermissionModeLine(mode, menus, model.actions::setPermissionMode, compact = true)
                }
            }
        }
        Row(Modifier.layoutId(ChatBarPart.Trailing), verticalAlignment = Alignment.CenterVertically) { trailing() }
    }
}
