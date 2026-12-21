package ca.oculair.baken.ui.chat.placement

import androidx.compose.runtime.compositionLocalOf
import ca.oculair.baken.data.node.placement.ReplicationIndicator

/** The focused chat's confirmed host and picker entry point are independent: placement may still be unknown. */
internal data class ChatExecution(
    val host: String?,
    val indicator: ReplicationIndicator?,
    val open: (() -> Unit)?,
    val moves: ChatMoves,
)

/** Binds the picker to the active conversation, never to a list of agents. */
internal class ChatMoves {
    var edit: String? = null
    var binding: ChatMoveBinding? = null
}

internal fun interface ChatMoveBinding {
    fun submit(target: String, name: String, edit: String?, execute: suspend () -> String?): Boolean
}

internal val LocalChatExecution = compositionLocalOf<ChatExecution?> { null }
