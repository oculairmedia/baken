package ca.oculair.baken.data.node.control

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The moves an owner (a core node) is running, one per agent (move-check-v1 NC-2, NC-5). A request for the target of
 * the move already running joins it, whoever started it; a request for another target of the same agent is refused
 * `busy` ([MoveRefusedException]).
 * The move runs in the long-lived scope its starter hands over, never in a caller's own scope, so a caller that goes
 * away cancels only its wait. An entry whose scope ended before it ran is dropped and the next request starts afresh.
 */
internal class MoveRequests<N, T> {
    private val lock = Mutex()
    private val running = mutableMapOf<Pair<N, MoveRequest>, Deferred<Result<T>>>()

    /** Joins or starts the move for [request]; [scope] owns a move this call starts. */
    suspend fun join(owner: N, request: MoveRequest, scope: CoroutineScope, move: suspend () -> T): T {
        while (true) {
            val (shared, started) = lock.withLock { runningOrNew(owner to request, scope, move) }
            awaitShared(shared)?.let { return it.getOrThrow() }
            // Only a move someone else started may be retried; a scope that ended before this call's move ran ends it.
            check(!started) { "The scope that owns this move has ended" }
        }
    }

    /** Waits for the move already running for [owner] and [request], or returns null when none is. */
    suspend fun joinIfRunning(owner: N, request: MoveRequest): T? {
        val shared = lock.withLock { live(owner to request) } ?: return null
        return awaitShared(shared)?.getOrThrow()
    }

    private fun runningOrNew(
        key: Pair<N, MoveRequest>,
        scope: CoroutineScope,
        move: suspend () -> T,
    ): Pair<Deferred<Result<T>>, Boolean> {
        live(key)?.let { return it to false }
        val sameAgent = running.keys.filter { (owner, other) -> owner == key.first && other.agentId == key.second.agentId }
        if (sameAgent.any { live(it) != null }) throw MoveRefusedException("busy")
        lateinit var self: Deferred<Result<T>>
        self = scope.async(start = CoroutineStart.LAZY) { transfer(key, move) { self } }
        running[key] = self
        return self to true
    }

    /** The entry for [key] unless it was cancelled before it could run, which is dropped. */
    private fun live(key: Pair<N, MoveRequest>): Deferred<Result<T>>? {
        val entry = running[key] ?: return null
        if (!entry.isCancelled) return entry
        running.remove(key)
        return null
    }

    /** The shared result, or null when the move's own scope ended while this caller still waits. */
    private suspend fun awaitShared(shared: Deferred<Result<T>>): Result<T>? = try {
        shared.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (!shared.isCancelled) throw cancelled
        null
    }

    private suspend fun transfer(
        key: Pair<N, MoveRequest>,
        move: suspend () -> T,
        self: () -> Deferred<Result<T>>,
    ): Result<T> = try {
        runCatching { move() }
    } finally {
        withContext(NonCancellable) { lock.withLock { if (running[key] === self()) running.remove(key) } }
    }
}
