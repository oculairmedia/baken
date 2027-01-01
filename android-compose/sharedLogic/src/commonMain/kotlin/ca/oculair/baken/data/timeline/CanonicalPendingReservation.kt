package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.timeline.api.OUTBOX_ADMISSION_MAX_BYTES
import ca.oculair.baken.data.timeline.api.OUTBOX_MAX_BYTES
import ca.oculair.baken.data.timeline.api.OutboxEntry
import ca.oculair.baken.data.timeline.api.OutboxEvent
import ca.oculair.baken.data.timeline.api.PendingSendPublication
import ca.oculair.baken.data.timeline.api.PendingSendReservation
import ca.oculair.baken.data.timeline.api.readOutbox
import ca.oculair.baken.data.timeline.api.replacing
import ca.oculair.baken.data.timeline.api.toOutboxEntry
import ca.oculair.baken.data.timeline.api.writeOutbox
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The already-decoded records at the durable revision that admitted a local send. */
internal class CommittedPendingReservation(
    val scope: TimelineScope,
    val revision: Long,
    val entries: List<OutboxEntry>,
)

/** A newer echo, retry or removal wins. Use this view only for the same durable revision. */
internal suspend fun TimelineBoundedStore.loadReservedPending(
    reservation: CommittedPendingReservation,
): List<CanonicalPendingLocalStore.Record> {
    return read(reservation.scope) {
        val entries = if (checkpoint().revision == reservation.revision) {
            reservation.entries
        } else {
            readOutbox(timelineCurrentTimeMillis())
        }
        entries.map { it.toRecord() }
    }
}

/** Durability precedes handoff to the transport, which runs outside the transaction. */
internal suspend fun TimelineBoundedStore.acceptPendingRecord(
    scope: TimelineScope,
    record: CanonicalPendingLocalStore.Record,
    onCommitted: ((CommittedPendingReservation) -> Unit)?,
    accept: () -> Boolean,
): Boolean {
    require(record.otid.isNotBlank())
    val reservation = reserve(scope, record, onCommitted != null)
    var accepted = false
    try {
        if (!bindReservation(scope, reservation, accept)) return false
        accepted = accept()
        if (accepted) reservation?.committed?.let { onCommitted?.invoke(it) }
    } finally {
        if (!accepted && reservation != null) releaseQuietly(scope, reservation)
    }
    return accepted
}

private fun TimelineBoundedStore.bindReservation(scope: TimelineScope, reservation: Reservation?, accept: () -> Boolean): Boolean {
    when (accept) {
        is PendingSendReservation -> {
            val held = reservation ?: return false
            accept.capture { event -> release(scope, held, event) }
        }
        is PendingSendPublication -> if (reservation == null) {
            accept.missingReservation()
            return false
        }
    }
    return true
}

private class Reservation(val before: OutboxEntry?, val written: OutboxEntry, val committed: CommittedPendingReservation?)

private suspend fun TimelineBoundedStore.reserve(
    scope: TimelineScope,
    record: CanonicalPendingLocalStore.Record,
    keepSnapshot: Boolean,
): Reservation? {
    return transaction(scope) {
        val now = timelineCurrentTimeMillis()
        val previous = readOutbox(now)
        val candidate = record.toOutboxEntry(now).stampedHere()
        if (record.attempt > 0 && previous.none { it.otid == record.otid && it.attempt == record.attempt }) {
            return@transaction null
        }
        if (admitted(previous, candidate)) {
            val entries = previous + candidate
            val revision = commitPendingOutbox(entries, OUTBOX_ADMISSION_MAX_BYTES)
            return@transaction Reservation(null, candidate, committedIf(keepSnapshot, scope, revision, entries))
        }
        val before = previous.first { it.otid == candidate.otid }
        val written = before.after(listOf(OutboxEvent.DispatchStart), now)?.sinceAttemptStart(before)
            ?.stampedHere() ?: return@transaction null
        val entries = previous.replacing(before.otid, written)
        val revision = commitPendingOutbox(entries)
        Reservation(before, written, committedIf(keepSnapshot, scope, revision, entries))
    }
}

internal suspend fun TimelineStoreTransaction.commitPendingOutbox(
    entries: List<OutboxEntry>,
    limit: Int = OUTBOX_MAX_BYTES,
): Long {
    writeOutbox(entries, limit)
    return nextRevision()
}

private fun committedIf(keep: Boolean, scope: TimelineScope, revision: Long, entries: List<OutboxEntry>): CommittedPendingReservation? =
    if (keep) CommittedPendingReservation(scope, revision, entries) else null

/** Cleanup cannot replace a transport refusal or cancellation. Recovery owns an unresolved record. */
private suspend fun TimelineBoundedStore.releaseQuietly(scope: TimelineScope, reservation: Reservation) {
    withContext(NonCancellable) { runCatching { release(scope, reservation, OutboxEvent.TransportRejected) } }
}

/** Restore a refusal or record uncertain delivery only while the exact reservation remains. */
private suspend fun TimelineBoundedStore.release(scope: TimelineScope, reservation: Reservation, outcome: OutboxEvent) {
    val before = reservation.before
    val written = reservation.written
    transaction<Unit>(scope) {
        val now = timelineCurrentTimeMillis()
        val previous = readOutbox(now)
        if (previous.none { it == written }) return@transaction
        val restored = when {
            outcome == OutboxEvent.Disconnected -> {
                val unknown = written.after(listOf(outcome), now) ?: return@transaction
                previous.replacing(written.otid, unknown)
            }
            before == null -> previous.filterNot { it.otid == written.otid }
            else -> previous.replacing(written.otid, before)
        }
        commitPendingOutbox(restored)
    }
}
