package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.runtime.delivery.PlacementRetryGuard
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/** One submission only. A queued turn cannot receive input until its own start is observed. */
internal class VoiceSteering : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VoiceSteering>

    @Volatile var explicitStop = false
    @Volatile var completedBeforeAck = false
    private val ready = CompletableDeferred<suspend (String) -> Boolean>()
    @Volatile private var closed = false
    private val ended = CompletableDeferred<Unit>()
    private val guard = PlacementRetryGuard(Mutex()) { !closed }

    fun start(send: suspend (String) -> Boolean) { ready.complete(send) }

    fun close() {
        closed = true
        ended.complete(Unit)
        ready.complete { false }
    }

    suspend fun steer(text: String): Boolean {
        val send = ready.await()
        if (closed) return false
        return try {
            coroutineScope {
                val delivery = async(guard) { send(text) }
                select {
                    delivery.onAwait { it }
                    ended.onAwait { delivery.cancel(); false }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An interrupted acknowledgement is ambiguous. Never replay it.
            false
        }
    }
}
