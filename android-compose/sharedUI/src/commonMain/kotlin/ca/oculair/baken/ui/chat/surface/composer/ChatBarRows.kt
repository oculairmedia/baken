package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_run_on
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LettaMotionTokens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import org.jetbrains.compose.resources.stringResource

/** The message list's own touches; null outside a chat page. */
internal val LocalComposerTimeline = staticCompositionLocalOf<InteractionSource?> { null }

/**
 * Dragging the messages puts an empty bar back to rest and closes the keyboard; a bar with something in it stays open.
 * Only a finger on the list counts: following a reply, paging and the keyboard moving the list are not drags, and a
 * mouse wheel is none either.
 */
@Composable
private fun RestWhenTheReaderDrags(empty: Boolean) {
    val timeline = LocalComposerTimeline.current ?: return
    val focus = LocalFocusManager.current
    val mayRest by rememberUpdatedState(empty)
    LaunchedEffect(timeline, focus) {
        timeline.interactions.collect { if (it is DragInteraction.Start && mayRest) focus.clearFocus() }
    }
}

/** Keep the same field (and IME session) in both layouts. Only its neighbours move. */
@Composable
internal fun ChatBarRows(
    model: ComposerModel,
    style: ComposerFieldStyle,
    plus: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    ComposerModelPickerHost(model)
    var focused by remember { mutableStateOf(false) }
    val expanded = focused || model.composer.text.isNotEmpty() || model.composer.hasPayload
    // The expanded field shares the controls' full inner width, not their button slots.
    val touch = touchStyle()
    val still = LocalReducedMotion.current || !touch
    val fieldPadding by animateDpAsState(
        if (expanded) 0.dp else TouchComposerDimens.fieldPadding,
        if (still) snap() else tween(LettaMotionTokens.CONTENT_SIZE_MILLIS),
        label = "chatBarFieldPadding",
    )
    val restingPadding = if (touch && !expanded) TouchComposerDimens.restingBarPadding else 0.dp
    if (touch) RestWhenTheReaderDrags(empty = !model.composer.hasPayload && model.composer.text.isEmpty())
    val leading = @Composable {
        if (model.offersOpenCanvas && !touchStyle()) {
            ComposerShowCanvasButton(onShowCanvas = { model.onIntent(ChatSurfaceIntent.OpenCanvas) })
        }
        plus()
    }
    val size = if (still) Modifier else Modifier.animateContentSize(tween(LettaMotionTokens.CONTENT_SIZE_MILLIS))
    Column(size.fillMaxWidth().onFocusChanged { if (!it.hasFocus) focused = false }.focusGroup()) {
        Row(
            Modifier.padding(vertical = restingPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (touch) TouchComposerDimens.restingBarSpacing else 0.dp),
        ) {
            if (!expanded) leading()
            Box(Modifier.weight(1f).padding(horizontal = fieldPadding, vertical = LettaDimens.Space.sm)) {
                ComposerTextField(
                    model,
                    style.copy(imeSend = touchStyle()),
                    Modifier.onFocusChanged { if (it.isFocused) focused = true },
                )
            }
            if (!expanded) trailing()
        }
        if (expanded) {
            Row(Modifier.fillMaxWidth().testTag(ComposerTestTags.CONTROLS), verticalAlignment = Alignment.CenterVertically) {
                leading()
                Spacer(Modifier.weight(1f))
                model.composer.permissionMode?.let { ComposerPermissionModeLine(it, model.actions::setPermissionMode, compact = true) }
                trailing()
            }
        }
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
