package ca.oculair.baken.util

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the watchers a native object calls back through. They have to end before that object is closed: a watcher that
 * outlives it calls into something that is gone.
 */
internal class NativeWatches {
    private class Watch(val stop: suspend () -> Unit, val close: () -> Unit)

    private val open = mutableListOf<Watch>()

    /** Keeps one watcher: [stop] waits for its last callback, [close] frees it. */
    fun add(stop: suspend () -> Unit, close: () -> Unit) {
        synchronized(open) { open += Watch(stop, close) }
    }

    /** Ends every watcher, also when the caller is cancelled. A second call does nothing. */
    suspend fun stop() {
        val ending = synchronized(open) { open.toList().also { open.clear() } }
        withContext(NonCancellable) {
            for (watch in ending) {
                runCatching { withTimeoutOrNull(STOP_TIMEOUT) { watch.stop() } }
                runCatching { watch.close() }
            }
        }
    }

    private companion object {
        val STOP_TIMEOUT = 2.seconds
    }
}
