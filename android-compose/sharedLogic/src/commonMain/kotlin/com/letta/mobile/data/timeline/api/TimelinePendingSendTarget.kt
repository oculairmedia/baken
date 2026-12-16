package com.letta.mobile.data.timeline.api

import com.letta.mobile.data.model.MessageContentPart
import com.letta.mobile.data.timeline.CanonicalPendingLocalStore.Delivery

/** Attempt-aware pending lifecycle, with compatibility delegation for writers without durable state. */
interface TimelinePendingSendTarget {
    /** Reserve durable pending capacity before invoking transport acceptance; false keeps the send queued. */
    suspend fun acceptPendingSend(
        attempt: TimelinePendingSendAttempt,
        content: String,
        attachments: List<MessageContentPart.Image>,
        accept: () -> Boolean,
    ): Boolean = accept()

    /** Reject queued retries whose echo or dismissal already removed the pending attempt. */
    suspend fun isPendingSendCurrent(attempt: TimelinePendingSendAttempt): Boolean = true

    /** Apply an outcome to the identified retry generation. */
    suspend fun markPendingSend(attempt: TimelinePendingSendAttempt, delivery: Delivery)
}

/**
 * A transport whose acknowledgement suspends must first return from [TimelinePendingSendTarget.acceptPendingSend].
 * The durable writer captures its exact reservation here, so completion cannot undo a newer attempt or an echo.
 * Stateless writers call [invoke] as usual and have no stored reservation to resolve.
 */
internal class PendingSendReservation : () -> Boolean {
    private var resolve: (suspend (OutboxEvent) -> Unit)? = null
    val durable: Boolean get() = resolve != null

    override fun invoke(): Boolean = true

    fun capture(completion: suspend (OutboxEvent) -> Unit) {
        check(resolve == null)
        resolve = completion
    }

    suspend fun release() = resolve?.invoke(OutboxEvent.TransportRejected)
    suspend fun uncertain() = resolve?.invoke(OutboxEvent.Disconnected)
}
