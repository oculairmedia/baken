package com.letta.mobile.data.runtime.delivery

/**
 * The failure text of a turn whose delivery the gate could not confirm; the turn's terminal reason keys the
 * [DeliveryFailureNotices.DELIVERY_UNCONFIRMED_KIND] family on it.
 */
internal const val INPUT_DELIVERY_UNCONFIRMED_REASON = "App Server did not confirm delivery of the input"

/** Leads the failure text of a user message the host refused to enqueue; the host's error follows it. */
internal const val INPUT_NOT_ENQUEUED_MARKER = "Input was not enqueued: "

/**
 * The copy for a message that did not reach the host: delivery unconfirmed, enqueue refused, or no
 * connection at all. Kept apart from the provider families of
 * [com.letta.mobile.data.runtime.TurnFailureNotices], which consults
 * it through [copyFor] and [kindForCopy].
 */
object DeliveryFailureNotices {
    /**
     * The host acknowledges inputs, yet none came for this message within the delivery gate. It
     * may still have arrived, so the copy asks for a refresh rather than a re-send.
     */
    const val DELIVERY_UNCONFIRMED_KIND: String = "delivery_unconfirmed"

    /** The host refused to enqueue the message; the copy names the host's error. */
    const val ENQUEUE_FAILED_KIND: String = "enqueue_failed"

    /** Copy for [DELIVERY_UNCONFIRMED_KIND] (the reference desktop client's wording). */
    const val DELIVERY_UNCONFIRMED_MESSAGE: String =
        "Message delivery could not be confirmed. Refresh to check before sending it again."

    /** Copy for a send refused before it left this device because the host link is down. */
    const val DEVICE_OFFLINE_MESSAGE: String = "Message failed to send: device connection unavailable."

    /**
     * The enqueue-failed copy naming [error]. Unlike every other family it carries the host's
     * refusal text, because that is what the person needs to act on. Only a refusal whose text
     * matched no other family reaches here (see
     * [com.letta.mobile.data.runtime.terminalReasonKind]), so a provider error is never
     * echoed; the text is still trimmed to [MAX_ENQUEUE_ERROR_CHARS].
     */
    fun enqueueFailedMessage(error: String?): String {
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
        else -> null
    }

    /** The delivery family whose copy [text] is, or null. Enqueue copy varies with the error, so it is matched by shape. */
    internal fun kindForCopy(text: String): String? = when {
        isEnqueueFailedCopy(text) -> ENQUEUE_FAILED_KIND
        text == DELIVERY_UNCONFIRMED_MESSAGE -> DELIVERY_UNCONFIRMED_KIND
        else -> null
    }

    private fun enqueueFailureCopy(reason: String?): String {
        val text = reason?.trim().orEmpty()
        if (isEnqueueFailedCopy(text)) return text
        return enqueueFailedMessage(text.substringAfter(INPUT_NOT_ENQUEUED_MARKER.trim()))
    }

    private fun isEnqueueFailedCopy(text: String): Boolean =
        text.startsWith(ENQUEUE_FAILED_PREFIX) && text.endsWith(ENQUEUE_FAILED_SUFFIX)

    private const val ENQUEUE_FAILED_PREFIX = "Failed to enqueue: "
    private const val ENQUEUE_FAILED_SUFFIX = ". Copy your message and try again."
    private const val ENQUEUE_UNKNOWN_ERROR = "unknown error"
    private const val MAX_ENQUEUE_ERROR_CHARS = 200
    private const val ELLIPSIS = "…"
}
