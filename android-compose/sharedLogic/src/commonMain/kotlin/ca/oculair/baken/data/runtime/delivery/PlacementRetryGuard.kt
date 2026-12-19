package ca.oculair.baken.data.runtime.delivery

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * An abort can win after the caller checks its lease but before the request registry schedules its sender.
 * Serialize that last check and the transport write with the abort marker. Waiting for the acknowledgement
 * is deliberately outside the lock, so an unresponsive server cannot hold up Stop.
 */
internal class PlacementRetryGuard(
    private val enqueueLock: Mutex,
    private val pending: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PlacementRetryGuard>

    suspend fun enqueue(send: suspend () -> Unit) = enqueueLock.withLock {
        currentCoroutineContext().ensureActive()
        if (!pending()) throw PlacementRetryDenied()
        send()
    }
}

/** The original refusal stands. No request was enqueued, so waiting for a reply would lose the refusal. */
internal class PlacementRetryDenied : IllegalStateException()
