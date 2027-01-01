package ca.oculair.baken.data.timeline.api

import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.timeline.CanonicalPendingLocalStore.Delivery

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

/**
 * A local send admitted to the outbox: the entry [before] and as [written], at the durable [revision]. [entries] is the
 * already decoded outbox of that revision; it is empty when nobody asked to publish it.
 */
internal class CommittedPendingReservation(
    /** Storage key of the conversation it was written for; it is published nowhere else. */
    val scopeKey: String,
    val revision: Long,
    val entries: List<OutboxEntry>,
    val before: OutboxEntry?,
    val written: OutboxEntry,
)

/** Hands the canonical writer's committed local row back to the submitting send. */
internal class PendingSendPublication(private val dispatch: () -> Boolean) : () -> Boolean {
    private var publish: (suspend () -> Unit)? = null
    var noReservation: Boolean = false
        private set

    override fun invoke(): Boolean = dispatch()

    fun missingReservation() {
        noReservation = true
    }

    fun capture(publication: suspend () -> Unit) {
        check(publish == null)
        publish = publication
    }

    suspend fun publishIfReserved(): Boolean {
        val publication = publish ?: return false
        publication()
        return true
    }
}
