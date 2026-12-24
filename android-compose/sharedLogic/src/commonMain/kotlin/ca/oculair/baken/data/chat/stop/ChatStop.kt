package ca.oculair.baken.data.chat.stop

/**
 * What the chat's Stop control shows. The value a control renders already names the reply it would
 * stop, so a press can never reach a later one: controls call [Offered.press] on the value they drew.
 */
sealed interface ChatStop {
    /** No stop is offered: nothing runs, or the host does not know which reply runs. */
    data object Hidden : ChatStop

    /** One known reply can be stopped. */
    interface Offered : ChatStop {
        /** Asks to stop exactly this reply. Pressing again while that request is out does nothing. */
        fun press()
    }

    /** The stop was asked for and the reply has not ended yet. */
    data object Stopping : ChatStop
}

/** Result of stopping the App Server reply observed at the press. */
enum class RunningReplyStop {
    /** The server accepted the stop. */
    Accepted,
    /** The command was sent but the answer is uncertain. */
    Pending,
    /** The selected reply has already ended. */
    Stale,
    /** The server refused the stop. */
    Refused,
    /** There is no observed reply. */
    Idle,
    /** There is not enough information to stop a reply. */
    Unknown,
}
