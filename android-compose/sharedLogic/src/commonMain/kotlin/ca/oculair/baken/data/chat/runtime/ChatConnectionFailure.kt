package ca.oculair.baken.data.chat.runtime

/** A live transcript survives interruption; a terminal failure clears the failed route. */
fun ChatSessionState.connectionInterrupted(
    message: String,
    retainTranscript: Boolean,
    reconnecting: Boolean = false,
): ChatSessionState = if (retainTranscript) {
    ChatSessionReducer.streamDisconnected(
        this, selectionGeneration, message, if (reconnecting) "Reconnecting…" else "Stream disconnected",
    )
} else {
    ChatSessionReducer.conversationLoadFailed(this, message)
}

/** Preserve the backend diagnostic, including the exception type when it has no message. */
fun Throwable.chatFailureMessage(fallback: String): String = message ?: this::class.simpleName ?: fallback
