package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.size
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_run_on
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ChatBarLayout
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ChatBarPart
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ChatBarSpacing
import ca.oculair.baken.ui.chat.surface.composer.chatbar.growIn
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import ca.oculair.baken.ui.theme.ChatExpressiveMotion
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import org.jetbrains.compose.resources.stringResource

/**
 * Dragging the messages puts an empty bar back to rest and closes the keyboard; a bar with something in it stays open.
 * Only a finger on the list counts: following a reply, paging and the keyboard moving the list are not drags, and a
 * mouse wheel is none either.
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

private val PointerSpacing = ChatBarSpacing(LettaDimens.Space.sm, room = 0.dp, besideText = TouchComposerDimens.fieldPadding)

/** The phone's resting bar is roomier. */
private val TouchSpacing = ChatBarSpacing(
    LettaDimens.Space.sm,
    room = TouchComposerDimens.restingBarPadding,
    besideText = TouchComposerDimens.fieldPadding + TouchComposerDimens.restingBarSpacing,
)

/**
 * One bar in two shapes. Every part exists once, so the field keeps its IME session, and between rest and expanded the
 * parts travel ([ChatBarLayout]) instead of being swapped.
 */
@Composable
internal fun ChatBarRows(
    model: ComposerModel,
    surface: BarSurface,
    plus: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    ComposerModelPickerHost(model)
    val touch = touchStyle()
    var focused by remember { mutableStateOf(false) }
    val expanded = focused || model.composer.text.isNotEmpty() || model.composer.hasPayload
    val progress = animateFloatAsState(
        if (expanded) 1f else 0f,
        if (LocalReducedMotion.current) snap() else ChatExpressiveMotion.defaultSpatial(),
        label = "chatBarProgress",
    )
    // Stays through the way back, so it can shrink out; the boolean changes only at the two ends.
    val showsMode by remember(progress) { derivedStateOf { progress.value > 0f } }
    RestWhenTheReaderDrags(!model.composer.hasPayload && model.composer.text.isEmpty(), surface.backToChat)
    val travel = LocalBarTravel.current
    val page = travel ?: standalonePage(surface.backToChat)
    ChatBarLayout(
        progress = { progress.value },
        spacing = if (touch) TouchSpacing else PointerSpacing,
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
                    page = if (surface.fieldHeight == null) 0f else page(),
                ),
                Modifier.onFocusChanged { if (it.isFocused) focused = true },
            )
        }
        model.composer.permissionMode?.takeIf { expanded || showsMode }?.let { mode ->
            Box(Modifier.layoutId(ChatBarPart.Mode).graphicsLayer { growIn(progress.value * page()) }) {
                if (surface.permissionMode || travel != null) {
                    ComposerPermissionModeLine(mode, model.actions::setPermissionMode, compact = true)
                }
            }
        }
        Row(Modifier.layoutId(ChatBarPart.Trailing), verticalAlignment = Alignment.CenterVertically) { trailing() }
    }
}

@Composable
internal fun executionSheetItem(): TouchSheetItem? {
    val execution = LocalChatExecution.current ?: return null
    val open = execution.open ?: return null
    return TouchSheetItem(
        label = stringResource(Res.string.composer_run_on),
        icon = LettaIcons.Server,
        onClick = { execution.moves.edit = null; open() },
    )
}

@Composable
internal fun rememberMoveEditor(): (QueuedKind, String) -> Boolean {
    val execution = LocalChatExecution.current
    return remember(execution) {
        { kind, id ->
            val move = kind is QueuedKind.Move
            if (move) {
                execution?.moves?.edit = id
                execution?.open?.invoke()
            }
            move
        }
    }
}

@Composable
private fun LeadingPlace(model: ComposerModel, page: () -> Float) {
    val canvas = !touchStyle() && model.host.openCanvas != null
    val showBack by remember(page) { derivedStateOf { page() < 1f } }
    val showCanvas by remember(page, canvas) { derivedStateOf { canvas && page() > 0f } }
    Box(
        Modifier.layout { measurable, constraints ->
            val icon = measurable.measure(constraints)
            val share = if (canvas) 1f else 1f - page()
            layout((icon.width * share).toInt(), icon.height) { icon.placeRelative(0, 0) }
        },
        contentAlignment = Alignment.Center,
    ) {
        if (showBack) Box(Modifier.size(TouchComposerDimens.actionTarget).graphicsLayer { growIn(1f - page()) }) {
            TouchOpenChatButton { model.onIntent(ChatSurfaceIntent.Expand) }
        }
        if (showCanvas) Box(
            Modifier.size(TouchComposerDimens.actionTarget).graphicsLayer { growIn(page()) },
            contentAlignment = Alignment.Center,
        ) {
            ComposerShowCanvasButton { model.onIntent(ChatSurfaceIntent.OpenCanvas) }
        }
    }
}

@Composable
private fun standalonePage(back: Boolean): () -> Float {
    val progress = animateFloatAsState(
        if (back) 0f else 1f,
        if (LocalReducedMotion.current) snap() else ChatExpressiveMotion.defaultSpatial(),
        label = "barPage",
    )
    return { progress.value.coerceIn(0f, 1f) }
}
