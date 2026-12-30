package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_run_on
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import ca.oculair.baken.ui.icons.LettaIcons
import org.jetbrains.compose.resources.stringResource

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
