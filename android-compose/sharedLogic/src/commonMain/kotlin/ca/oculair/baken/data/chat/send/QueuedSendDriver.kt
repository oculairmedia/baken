package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.transport.appserver.stop.RunningReplyStop
import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.Telemetry
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import ca.oculair.baken.data.transport.api.TurnStopOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.time.Duration.Companion.milliseconds

/** What [QueuedSendDriver] needs from the coordinator that owns the turn state. */
internal interface QueuedSendTurns {
    /** Runs [block] under the coordinator's turn-state lock. */
    suspend fun <T> serialized(block: suspend () -> T): T

    /** The transport still owns a turn for [conversationId]. */
    fun hasActiveTurn(conversationId: QueueConversationId): Boolean

    /** Asks the transport to stop [conversationId]'s turn; null when it had none to stop. */
    fun abortTurn(conversationId: QueueConversationId): Deferred<TurnStopOutcome>?

    /** Stops the reply observed for this conversation. */
    suspend fun stopRunningReply(conversationId: QueueConversationId): RunningReplyStop

    /** Reports one refused Send now request. */
    fun steerRefused(conversationId: QueueConversationId) = Unit

    /** Dispatches [item] as a new turn (optimistic row included); false when not accepted. Locked. */
    suspend fun dispatch(item: QueuedChatSend, clearComposer: Boolean = false): Boolean
}

/** The queue transitions [QueuedSendDriver] reports. */
private enum class QueueEvent(val wireName: String) {
    Paused("queue.paused"),
    Cancelled("queue.cancelled"),
    Resumed("queue.resumed"),
    SendNow("queue.sendNow"),
    Dispatched("queue.dispatched"),
    DrainDeferred("queue.drainDeferred"),
    DrainRecovered("queue.drainRecovered"),
    HeldByOtherClient("queue.heldByOtherClient"),
    OtherClientReleased("queue.otherClientReleased"),
}

/**
 * Runs the [ChatSendQueue] against the live transport.
 *
 * A message sent while its conversation is busy is queued here instead of failing. The head runs
 * once the running turn is over: after its terminal ([onTurnFinishedLocked]), on [resume], or right
 * after the current turn is aborted to push an item through ([sendNow]). A Stop pauses the queue
 * ([onStopped]), matching the App Server, which parks its own queue on `abort_message`.
 *
 * The transport retires a turn a moment after its terminal frame is published, so a drain that
 * still sees the turn retries briefly instead of dispatching into a busy rejection, then keeps
 * retrying with capped exponential backoff. Readiness signals interrupt the wait without resuming
 * a queue the user paused.
 */
internal class QueuedSendDriver(
    private val scope: CoroutineScope,
    private val queue: ChatSendQueue,
    private val turns: QueuedSendTurns,
    private val retry: DrainRetry = DrainRetry(),
    otherClientBackoff: OtherClientHold.Backoff = OtherClientHold.Backoff(),
) {
    /** Fast retirement retry cadence before capped backoff begins. */
    data class DrainRetry(val delayMs: Long = DRAIN_RETRY_DELAY_MS, val attempts: Int = DRAIN_RETRY_ATTEMPTS)

    private val requestingSteer = mutableSetOf<QueueConversationId>()
    private val steerTerminal = mutableSetOf<QueueConversationId>()
    private val stopHolds = mutableMapOf<QueueConversationId, Long>()
    private var nextStopHold = 0L
    private val drainLock = SynchronizedObject()
    private val drains = HashMap<QueueConversationId, Job>()
    private val backoff = OtherClientHold.Backoff(initialMs = DRAIN_BACKOFF_INITIAL_MS)
    private val retryCounts = HashMap<QueueConversationId, Int>()
    private val backingOff = HashSet<QueueConversationId>()
    private val otherClientHold = OtherClientHold(scope, otherClientBackoff) { conversationId ->
        turns.serialized { releaseOtherClientHoldLocked(conversationId) }
    }

    /**
     * One user submission under the lifecycle lock: never pass a waiting head. A null position
     * means immediate acceptance; otherwise the existing queue owns the send and its retries.
     */
    suspend fun submitLocked(item: QueuedChatSend): Int? =
        if (!queue.hasItems(item.conversationId) && turns.dispatch(item, clearComposer = true)) null
        else enqueueLocked(item)

    /**
     * A user Stop, dispatched synchronously: the queue pauses only when the transport had a turn to
     * stop. The returned value completes with how that Stop ended; null when there was no turn.
     */
    fun stop(conversationId: QueueConversationId): Deferred<TurnStopOutcome>? {
        val outcome = turns.abortTurn(conversationId) ?: return null
        onStopped(conversationId)
        return outcome
    }

    /** Move and edit requests use the same lock and FIFO as submitted messages. */
    @OptIn(ExperimentalUuidApi::class)
    suspend fun move(conversation: QueueConversationId, move: QueuedKind.Move, edit: QueuedSendId? = null) {
        turns.serialized {
            if (edit == null) {
                val item = QueuedChatSend(QueuedSendId("move-${Uuid.random()}"), conversation, "", kind = move)
                queue.enqueue(item)
            } else {
                val old = queue.queueFor(conversation).items.singleOrNull { it.id == edit } ?: return@serialized
                if (old.executing || old.kind !is QueuedKind.Move) return@serialized
                queue.replace(old.copy(kind = move, failure = null))
            }
            if (!turns.hasActiveTurn(conversation)) drainLocked(conversation)
        }
    }

    suspend fun enqueueLocked(item: QueuedChatSend): Int {
        stopHolds.remove(item.conversationId)
        val position = queue.enqueue(item)
        // A new send is the "next input" that releases a paused queue on the App Server too.
        if (queue.queueFor(item.conversationId).items.firstOrNull()?.failure == null) queue.resume(item.conversationId)
        if (!turns.hasActiveTurn(item.conversationId)) drainLocked(item.conversationId)
        return position
    }

    /** The conversation's turn reached its terminal (caller holds the turn lock). */
    suspend fun onTurnFinishedLocked(conversationId: QueueConversationId) {
        if (conversationId in requestingSteer) steerTerminal.add(conversationId)
        otherClientHold.reset(conversationId)
        if (queue.hasItems(conversationId)) drainLocked(conversationId)
    }

    /**
     * [item] bounced off another client's turn in its conversation (caller
     * holds the turn lock). It waits at the head for that turn's end, never failing.
     */
    fun holdForOtherClientLocked(item: QueuedChatSend) {
        queue.holdForOtherClient(item)
        report(QueueEvent.HeldByOtherClient, item.conversationId, item.id)
        if (item.conversationId !in requestingSteer) otherClientHold.schedule(item.conversationId)
    }

    /** A terminal this device does not own: another client's turn may have ended, so try again. */
    suspend fun onForeignTerminalLocked(
        alreadyDrained: QueueConversationId? = null,
        ended: QueueConversationId? = null,
    ) {
        if (ended != null && ended in requestingSteer) steerTerminal.add(ended)
        queue.state.value.keys.toList().forEach {
            when {
                queue.queueFor(it).heldByOtherClient -> releaseOtherClientHoldLocked(it)
                it == alreadyDrained -> Unit
                else -> drainLocked(it)
            }
        }
    }

    /** Reconnected transport: retry waiting heads now, without releasing a user pause. */
    suspend fun onTransportReadyLocked() = onForeignTerminalLocked()

    private suspend fun releaseOtherClientHoldLocked(conversationId: QueueConversationId) {
        // A foreign terminal can race the transport's retirement, or the next autonomous wake.
        // Keep observing ownership until idle instead of spending the only backstop on a busy drain.
        if (turns.hasActiveTurn(conversationId)) {
            otherClientHold.reset(conversationId)
            otherClientHold.schedule(conversationId)
            return
        }
        otherClientHold.cancel(conversationId)
        if (!queue.releaseOtherClientHold(conversationId)) return
        report(QueueEvent.OtherClientReleased, conversationId)
        drainLocked(conversationId)
    }

    /** Installs a provisional pause before the RPC can publish a terminal. */
    suspend fun holdForStop(conversationId: QueueConversationId): suspend (Boolean) -> Unit = turns.serialized {
        if (queue.isPaused(conversationId) || !queue.hasItems(conversationId)) return@serialized {}
        val generation = ++nextStopHold
        stopHolds[conversationId] = generation
        onStopped(conversationId)
        val finish: suspend (Boolean) -> Unit = { keep ->
            turns.serialized {
                if (stopHolds[conversationId] == generation) {
                    stopHolds.remove(conversationId)
                    if (!keep) {
                        queue.resume(conversationId)
                        drainLocked(conversationId)
                    }
                }
            }
        }
        finish
    }

    /** A user Stop: hold what is queued. */
    fun onStopped(conversationId: QueueConversationId) {
        cancelDrain(conversationId)
        if (queue.pause(conversationId)) report(QueueEvent.Paused, conversationId)
    }

    /** A terminal disconnect: hold every queue rather than drop what the user typed. */
    fun onDisconnected() {
        stopHolds.clear()
        queue.pauseAll().forEach {
            cancelDrain(it)
            report(QueueEvent.Paused, it)
        }
    }

    suspend fun cancel(id: QueuedSendId): Boolean = turns.serialized {
        val conversation = queue.conversationOf(id) ?: return@serialized false
        if (queue.queueFor(conversation).items.any { it.id == id && it.executing }) return@serialized false
        val removed = queue.remove(id) ?: return@serialized false
        if (queue.queueFor(removed.conversationId).items.isEmpty()) {
            cancelDrain(removed.conversationId)
            retryCounts.remove(removed.conversationId)
            backingOff.remove(removed.conversationId)
        }
        report(QueueEvent.Cancelled, removed.conversationId, id)
        true
    }

    suspend fun resume(conversationId: QueueConversationId) = turns.serialized {
        stopHolds.remove(conversationId)
        queue.resume(conversationId)
        report(QueueEvent.Resumed, conversationId)
        drainLocked(conversationId)
    }

    /**
     * Makes [id] the next message to run and ends the current turn so it runs now. Items it
     * jumps keep their order behind it. With no turn running it simply drains.
     */
    suspend fun sendNow(id: QueuedSendId): Boolean {
        val conversationId = turns.serialized { prepareSendNow(id) } ?: return false
        var answer: RunningReplyStop? = null
        try {
            answer = turns.stopRunningReply(conversationId)
        } finally {
            withContext(NonCancellable) {
                turns.serialized { settleSendNow(conversationId, answer) }
            }
        }
        return true
    }

    private suspend fun settleSendNow(conversationId: QueueConversationId, answer: RunningReplyStop?) {
        requestingSteer.remove(conversationId)
        val terminal = steerTerminal.remove(conversationId)
        when {
            answer == RunningReplyStop.Refused -> turns.steerRefused(conversationId)
            terminal || answer == RunningReplyStop.Idle || answer == RunningReplyStop.Stale -> {
                queue.releaseOtherClientHold(conversationId)
                drainLocked(conversationId)
            }
        }
    }

    private fun prepareSendNow(id: QueuedSendId): QueueConversationId? {
        val conversationId = queue.conversationOf(id) ?: return null
        val head = queue.queueFor(conversationId).items.firstOrNull()
        if (head?.executing == true || conversationId in requestingSteer) return null
        if (head?.failure != null && head.id != id) return null
        stopHolds.remove(conversationId)
        requestingSteer.add(conversationId)
        queue.promote(id)
        queue.resume(conversationId)
        otherClientHold.cancel(conversationId)
        otherClientHold.reset(conversationId)
        cancelDrain(conversationId)
        queue.releaseOtherClientHold(conversationId)
        report(QueueEvent.SendNow, conversationId, id)
        return conversationId
    }

    /** Runs the head now, interrupting any pending backoff on a readiness signal. */
    private suspend fun drainLocked(conversationId: QueueConversationId) {
        cancelDrain(conversationId)
        if (!drainOnceLocked(conversationId)) scheduleDrain(conversationId)
    }

    private fun cancelDrain(conversationId: QueueConversationId) {
        synchronized(drainLock) { drains.remove(conversationId)?.cancel() }
    }

    private fun scheduleDrain(conversationId: QueueConversationId) {
        synchronized(drainLock) {
            if (drains[conversationId]?.isActive == true) return
            val job = scope.launch { drainWithRetry(conversationId) }
            drains[conversationId] = job
            job.invokeOnCompletion {
                synchronized(drainLock) { if (drains[conversationId] === job) drains.remove(conversationId) }
            }
        }
    }

    private suspend fun drainWithRetry(conversationId: QueueConversationId) {
        var attempt = 0
        while (true) {
            val waitMs = if (attempt < retry.attempts) retry.delayMs else backoff.delayMs(attempt - retry.attempts)
            delay(waitMs.milliseconds)
            val finished = turns.serialized {
                attempt = (retryCounts[conversationId] ?: 0) + 1
                retryCounts[conversationId] = attempt
                val drained = drainOnceLocked(conversationId)
                if (fellBackToBackoff(conversationId, drained, attempt)) {
                    report(QueueEvent.DrainDeferred, conversationId, attempts = attempt)
                }
                drained
            }
            if (finished) return
        }
    }

    private fun fellBackToBackoff(conversationId: QueueConversationId, drained: Boolean, attempt: Int): Boolean =
        !drained && attempt >= retry.attempts && backingOff.add(conversationId)

    private fun runnableHead(conversationId: QueueConversationId): QueuedChatSend? {
        val waiting = queue.queueFor(conversationId)
        return waiting.items.firstOrNull()?.takeUnless { waiting.paused || waiting.heldByOtherClient }
    }

    /** True when the drain is finished (dispatched, or nothing runnable); false to retry. */
    private suspend fun drainOnceLocked(conversationId: QueueConversationId): Boolean {
        if (conversationId in requestingSteer) return true
        val next = runnableHead(conversationId)?.takeUnless { it.executing } ?: return true
        if (turns.hasActiveTurn(conversationId)) return false
        if (next.kind is QueuedKind.Move) {
            startMove(next, next.kind)
            return true
        }
        return dispatchMessage(conversationId, next)
    }

    private suspend fun dispatchMessage(conversationId: QueueConversationId, next: QueuedChatSend): Boolean {
        // The queue owns presentation until dispatch has published the transcript row. Keeping
        // the head here also avoids a disappear/reappear pulse when the transport rejects a retry.
        val dispatched = runCatching { turns.dispatch(next) }.getOrElse { failure ->
            if (failure is CancellationException || failure !is Exception) throw failure
            false
        }
        if (!dispatched) return false
        completeDispatch(conversationId, next)
        return true
    }

    private fun startMove(item: QueuedChatSend, move: QueuedKind.Move) {
        queue.replace(item.copy(executing = true, failure = null))
        // The user may need to verify the destination. Never hold the turn mutex across that wait.
        scope.launch {
            val reason = try {
                move.execute()
            } catch (failure: CancellationException) {
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw failure
                "Move interrupted"
            } catch (_: Exception) {
                "Move failed"
            }
            turns.serialized {
                if (reason != null) {
                    queue.replace(item.copy(failure = reason))
                } else {
                    completeDispatch(item.conversationId, item)
                    drainLocked(item.conversationId)
                }
            }
        }
    }

    private fun completeDispatch(conversationId: QueueConversationId, next: QueuedChatSend) {
        queue.remove(next.id)
        val attempts = retryCounts.remove(conversationId)
        if (backingOff.remove(conversationId)) {
            report(QueueEvent.DrainRecovered, conversationId, next.id, attempts = attempts)
        }
        report(QueueEvent.Dispatched, conversationId, next.id)
    }

    private fun report(
        event: QueueEvent,
        conversationId: QueueConversationId,
        id: QueuedSendId? = null,
        attempts: Int? = null,
    ) {
        Telemetry.event(
            TELEMETRY_TAG, event.wireName,
            "conversationId" attr conversationId.value,
            "otid" attr id?.value,
            "depth" attr queue.queueFor(conversationId).items.size,
            "attempts" attr attempts,
        )
    }

    private companion object {
        const val TELEMETRY_TAG = "ChatSendQueue"
        const val DRAIN_BACKOFF_INITIAL_MS = 500L
        const val DRAIN_RETRY_DELAY_MS = 50L
        const val DRAIN_RETRY_ATTEMPTS = 40
    }
}
