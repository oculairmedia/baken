package com.letta.mobile.data.node.control

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Join concurrent requests for the same move. An ended move is never replayed to a later caller. */
internal class MoveRequests<N, T> {
    private val lock = Mutex()
    private val running = mutableMapOf<Pair<N, MoveRequest>, CompletableDeferred<T>>()

    suspend fun join(owner: N, request: MoveRequest, move: suspend () -> T): T {
        val key = owner to request
        val mine = CompletableDeferred<T>()
        val shared = lock.withLock {
            running[key]?.takeIf { it.isActive } ?: mine.also { running[key] = it }
        }
        if (shared !== mine) return shared.await()
        try {
            return move().also { mine.complete(it) }
        } catch (failure: Throwable) {
            mine.completeExceptionally(failure)
            throw failure
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (running[key] === mine) running.remove(key)
                }
            }
        }
    }
}
