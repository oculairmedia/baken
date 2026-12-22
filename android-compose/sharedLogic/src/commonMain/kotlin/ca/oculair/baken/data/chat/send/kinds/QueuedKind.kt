package ca.oculair.baken.data.chat.send.kinds

/** Client-side queue operation. Message text and attachment fields retain their existing wire format. */
sealed interface QueuedKind {
    /** A normal message; sent by the coordinator with the original otid. */
    data object Message : QueuedKind

    /** A placement barrier. [execute] returns a refusal reason, or null only after verified attachment. */
    class Move(val target: String, val name: String, val execute: suspend () -> String?) : QueuedKind
}
