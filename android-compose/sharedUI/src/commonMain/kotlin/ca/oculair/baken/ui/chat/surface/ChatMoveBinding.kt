package ca.oculair.baken.ui.chat.surface

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import ca.oculair.baken.data.chat.branch.ConversationHolder
import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import ca.oculair.baken.ui.chat.placement.ChatMoveBinding
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState

private fun ChatUiState.canMoveImmediately(): Boolean = !isRunInFlight && runPhase?.isBusy != true && sendQueue.isEmpty

@Composable
internal fun BindChatMoves(session: ChatSurfaceSession, holder: ConversationHolder?, conversation: ConversationState) {
    val moves = LocalChatExecution.current?.moves ?: return
    if (!session.canSendStarterPrompts || conversation !is ConversationState.Ready) return
    DisposableEffect(moves, session, holder, conversation.conversationId) {
        val binding = moveBinding(session, holder)
        moves.binding = binding
        onDispose {
            if (moves.binding === binding) {
                moves.binding = null
                moves.edit = null
            }
        }
    }
}

private fun moveBinding(session: ChatSurfaceSession, holder: ConversationHolder?): ChatMoveBinding {
    val actions = session.port.actions
    return ChatMoveBinding { target, name, edit, execute ->
        val chat = session.uiState
        if (edit == null && chat.canMoveImmediately()) {
            return@ChatMoveBinding false
        }
        val operation = queuedMove(target, name, holder, execute)
        val editing = chat.sendQueue.items.firstOrNull { it.id.value == edit && it.kind is QueuedKind.Move }?.id
        if (edit != null && editing == null) {
            actions.reportComposerError("This queued move can no longer be edited")
        } else if (!actions.queueMove(operation, editing)) {
            actions.reportComposerError("This conversation cannot queue a move")
        }
        true
    }
}

private fun queuedMove(
    target: String,
    name: String,
    holder: ConversationHolder?,
    execute: suspend () -> String?,
): QueuedKind.Move {
    // Resume after a verification timeout must not issue a second node.agent.move.
    var moved = false
    return QueuedKind.Move(target, name) {
        if (!moved) {
            execute()?.let { return@Move it }
            moved = true
        }
        holder?.awaitQueueAttachment(target)
    }
}
