package ca.oculair.baken.data.runtime.delivery

/**
 * The failure text of a turn whose delivery the gate could not confirm; the turn's terminal reason keys the
 * [DeliveryFailureNotices.DELIVERY_UNCONFIRMED_KIND] family on it.
 */
internal const val INPUT_DELIVERY_UNCONFIRMED_REASON = "App Server did not confirm delivery of the input"

/** Leads the failure text of a user message the host refused to enqueue; the host's error follows it. */
internal const val INPUT_NOT_ENQUEUED_MARKER = "Input was not enqueued: "

/** This client's own last turn was still ending: the message was not delivered and its id was released, so it can go again. */
internal const val INPUT_REFUSED_TURN_ENDING_KIND = "input_refused_turn_ending"

/** Why a follow-up could not join the turn it found, when that turn is ending. Nothing was delivered for either. */
internal val ENDING_TURN_REASONS = setOf("engine_has_no_active_turn", "active_turn_is_stale")

/**
 * Whether [reason] is the engine's text for a message the host refused because this client's last turn was ending.
 * A refusal for another device's turn does not match: the host keeps that message's id, so a resend would be
 * answered as a duplicate and never run.
 */
internal fun isRefusedByEndingTurn(reason: String): Boolean =
    reason.startsWith(INPUT_NOT_ENQUEUED_MARKER) && ENDING_TURN_REASONS.any(reason::endsWith)

/**
 * The copy for a message that did not reach the host: delivery unconfirmed, enqueue refused, or no
 * connection at all. Kept apart from the provider families of
 * [ca.oculair.baken.data.runtime.TurnFailureNotices], which consults
 * it through [copyFor] and [kindForCopy].
 */
internal object DeliveryFailureNotices {
    /**
     * The host acknowledges inputs, yet none came for this message within the delivery gate. It
     * may still have arrived, so the copy asks for a refresh rather than a re-send.
     */
    const val DELIVERY_UNCONFIRMED_KIND: String = "delivery_unconfirmed"

    /** The host refused to enqueue the message; the copy names the host's error. */
    const val ENQUEUE_FAILED_KIND: String = "enqueue_failed"

    private val holderRefusals = mapOf(
        "server storage; not sent" to "Not sent. The server could not save the request. Try again.",
        "delivery spent" to "Outcome unknown. Check the agent's work first.",
        "holder storage; not sent" to "Not sent. The device could not save your message. Try again.",
        "device offline; not sent" to "The agent's device is offline; your message was not sent.",
        "moving; not sent" to "The agent is moving; your message was not sent.",
        "busy" to "The agent is busy. Wait a moment and try again.",
        "not supported yet" to "This input is not supported yet when the agent runs on another device.",
    )
    private const val NOT_HOLDER_COPY = "This server does not hold the agent; your message was not sent."

    internal fun holderRefusalKind(reason: String): String? {
        val error = reason.removePrefix(INPUT_NOT_ENQUEUED_MARKER)
        return when {
            error == "delivery unknown" -> DELIVERY_UNCONFIRMED_KIND
            error in holderRefusals || isNotHolder(error) -> ENQUEUE_FAILED_KIND
            else -> null
        }
    }

    /** Copy for [DELIVERY_UNCONFIRMED_KIND] (the reference desktop client's wording). */
    const val DELIVERY_UNCONFIRMED_MESSAGE: String =
        "Message delivery could not be confirmed. Refresh to check before sending it again."

    /** Copy for a send refused before it left this device because the host link is down. */
    const val DEVICE_OFFLINE_MESSAGE: String = "Message failed to send: device connection unavailable."

    /**
     * The enqueue-failed copy naming [error]. Unlike every other family it carries the host's
     * refusal text, because that is what the person needs to act on. Only a refusal whose text
     * matched no other family reaches here (see
     * [ca.oculair.baken.data.runtime.terminalReasonKind]), so a provider error is never
     * echoed; the text is still trimmed to [MAX_ENQUEUE_ERROR_CHARS].
     */
    fun enqueueFailedMessage(error: String?): String {
        if (error != null && '{' in error) return "$ENQUEUE_FAILED_PREFIX$ENQUEUE_UNKNOWN_ERROR$ENQUEUE_FAILED_SUFFIX"
        val trimmed = error?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: ENQUEUE_UNKNOWN_ERROR
        val bounded = if (trimmed.length > MAX_ENQUEUE_ERROR_CHARS) {
            trimmed.take(MAX_ENQUEUE_ERROR_CHARS).trimEnd() + ELLIPSIS
        } else {
            trimmed
        }
        return "$ENQUEUE_FAILED_PREFIX$bounded$ENQUEUE_FAILED_SUFFIX"
    }

    /**
     * The copy for [kind] when it is a delivery family, else null. For an enqueue refusal [reason]
     * supplies the host's error; already-built copy (the Iroh path) passes through unchanged.
     */
    internal fun copyFor(kind: String?, reason: String?): String? = when (kind) {
        DELIVERY_UNCONFIRMED_KIND -> DELIVERY_UNCONFIRMED_MESSAGE
        ENQUEUE_FAILED_KIND -> enqueueFailureCopy(reason)
        INPUT_REFUSED_TURN_ENDING_KIND -> "The previous turn is still finishing; your message was not sent."
        else -> null
    }

    /** The delivery family whose copy [text] is, or null. Enqueue copy varies with the error, so it is matched by shape. */
    internal fun kindForCopy(text: String): String? = when {
        isRefusalCopy(text) -> ENQUEUE_FAILED_KIND
        text == DELIVERY_UNCONFIRMED_MESSAGE -> DELIVERY_UNCONFIRMED_KIND
        else -> null
    }

    private fun enqueueFailureCopy(reason: String?): String {
        val text = reason?.trim().orEmpty()
        if (isRefusalCopy(text)) return text
        val error = text.removePrefix(INPUT_NOT_ENQUEUED_MARKER)
        holderRefusals[error]?.let { return it }
        if (isNotHolder(error)) return NOT_HOLDER_COPY
        return enqueueFailedMessage(text.substringAfter(INPUT_NOT_ENQUEUED_MARKER.trim()))
    }

    /** [text] is already what the person reads about a message that was not sent. */
    private fun isRefusalCopy(text: String): Boolean =
        isEnqueueFailedCopy(text) || text in holderRefusals.values || text == NOT_HOLDER_COPY

    private fun isNotHolder(error: String): Boolean = error == "not_holder" || error.startsWith("not_holder: ")

    private fun isEnqueueFailedCopy(text: String): Boolean =
        text.startsWith(ENQUEUE_FAILED_PREFIX) && text.endsWith(ENQUEUE_FAILED_SUFFIX)

    private const val ENQUEUE_FAILED_PREFIX = "Failed to enqueue: "
    private const val ENQUEUE_FAILED_SUFFIX = ". Copy your message and try again."
    private const val ENQUEUE_UNKNOWN_ERROR = "unknown error"
    private const val MAX_ENQUEUE_ERROR_CHARS = 200
    private const val ELLIPSIS = "…"
}
