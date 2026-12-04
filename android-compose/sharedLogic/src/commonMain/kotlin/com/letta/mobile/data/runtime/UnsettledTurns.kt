package com.letta.mobile.data.runtime

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Runtime keys whose lease was released while their server turn may still be running: the lease
 * ended without a server terminal and no abort of that turn was confirmed (the abort failed, timed
 * out, was not sent because an earlier one was already requested, or was withheld because the lease
 * never learned its run id).
 *
 * A key stays here until the server shows the turn is over:
 * - [settle] after a confirmed abort on the key, or a server terminal on a later lease of the key
 *   (the server runs one turn per runtime at a time, so a later turn ending means this one did);
 * - its connection generation ends, since the server cancels an unobserved turn on WS close.
 */
internal class UnsettledTurns(private val liveGeneration: () -> Long) {
    private val lock = SynchronizedObject()
    private val generations = mutableMapOf<TurnRuntimeKey, Long>()

    /** [key]'s turn, last observed on connection [generation], may still run on the server. */
    fun note(key: TurnRuntimeKey, generation: Long) = synchronized(lock) {
        generations[key] = maxOf(generations[key] ?: generation, generation)
    }

    /** The server showed [key]'s turn is over. */
    fun settle(key: TurnRuntimeKey) {
        synchronized(lock) { generations.remove(key) }
    }

    /** The keys whose server turn may still run on the live connection. */
    fun keys(): Set<TurnRuntimeKey> = synchronized(lock) {
        val live = liveGeneration()
        generations.entries.removeAll { it.value < live }
        generations.keys.toSet()
    }
}
