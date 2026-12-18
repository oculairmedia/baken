package com.letta.mobile.data.node.control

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
 * Concurrent requests join one move, whoever started it (move-check-v1 NC-2). The move runs in the scope of the request
 * that started it; a request that joins only waits. Disconnecting cancels only that caller's wait, and a joiner whose
 * starter went away asks again instead of inheriting its cancellation.
 */
internal class MoveRequests<N, T> {
    private val lock = Mutex()
    private val running = mutableMapOf<Pair<N, MoveRequest>, Deferred<Result<T>>>()

    suspend fun join(owner: N, request: MoveRequest, scope: CoroutineScope, move: suspend () -> T): T {
        val key = owner to request
        val shared = lock.withLock {
            running.getOrPut(key) { scope.async(start = CoroutineStart.LAZY) { transfer(key, move) } }
        }
        return awaitShared(shared) ?: join(owner, request, scope, move)
    }

    /** Waits for the move already running for [owner] and [request], or returns null when none is. */
    suspend fun joinIfRunning(owner: N, request: MoveRequest): T? {
        val shared = lock.withLock { running[owner to request] } ?: return null
        return awaitShared(shared)
    }

    /** The shared result, or null when the move's starter was cancelled while this caller still waits. */
    private suspend fun awaitShared(shared: Deferred<Result<T>>): T? = try {
        shared.await().getOrThrow()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (!shared.isCancelled) throw cancelled
        null
    }

    private suspend fun transfer(key: Pair<N, MoveRequest>, move: suspend () -> T): Result<T> = try {
        runCatching { move() }
    } finally {
        withContext(NonCancellable) { lock.withLock { running.remove(key) } }
    }
}
