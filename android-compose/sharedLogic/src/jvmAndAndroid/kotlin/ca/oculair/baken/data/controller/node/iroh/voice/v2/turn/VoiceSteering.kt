package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.runtime.delivery.PlacementRetryGuard
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** One submission only. A queued turn cannot receive input until its own start is observed. */
internal class VoiceSteering : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VoiceSteering>

    private val ready = CompletableDeferred<suspend (String) -> Boolean>()
    @Volatile private var closed = false
    private val guard = PlacementRetryGuard(Mutex()) { !closed }

    fun start(send: suspend (String) -> Boolean) { ready.complete(send) }

    fun close() {
        closed = true
        ready.complete { false }
    }

    suspend fun steer(text: String): Boolean {
        val send = ready.await()
        if (closed) return false
        return try {
            withContext(guard) { send(text) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An interrupted acknowledgement is ambiguous. Never replay it.
            false
        }
    }
}
