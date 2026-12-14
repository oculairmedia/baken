package com.letta.mobile.data.node.control

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Concurrent requests join one host-owned move. Disconnecting cancels only that caller's wait. */
internal class MoveRequests<N, T>(private val scope: CoroutineScope) {
    private val lock = Mutex()
    private val running = mutableMapOf<Pair<N, MoveRequest>, Deferred<Result<T>>>()

    suspend fun join(owner: N, request: MoveRequest, move: suspend () -> T): T {
        val key = owner to request
        val shared = lock.withLock {
            running.getOrPut(key) {
                scope.async(start = CoroutineStart.LAZY) { transfer(key, move) }
            }
        }
        return shared.await().getOrThrow()
    }

    private suspend fun transfer(key: Pair<N, MoveRequest>, move: suspend () -> T): Result<T> = try {
        runCatching { move() }
    } finally {
        withContext(NonCancellable) { lock.withLock { running.remove(key) } }
    }
}
