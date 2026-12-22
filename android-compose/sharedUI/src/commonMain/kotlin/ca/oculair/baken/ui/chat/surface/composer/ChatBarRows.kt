package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_run_on
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.TouchComposerDimens
import org.jetbrains.compose.resources.stringResource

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
    val fieldPadding = if (expanded) 0.dp else TouchComposerDimens.fieldPadding
    val leading = @Composable {
        if (model.offersOpenCanvas && !touchStyle()) {
            ComposerShowCanvasButton(onShowCanvas = { model.onIntent(ChatSurfaceIntent.OpenCanvas) })
        }
        plus()
    }
    Column(Modifier.fillMaxWidth().onFocusChanged { if (!it.hasFocus) focused = false }.focusGroup()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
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
