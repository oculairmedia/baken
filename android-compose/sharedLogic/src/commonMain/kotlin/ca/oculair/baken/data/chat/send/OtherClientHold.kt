package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.runtime.TurnFailureNotice
import ca.oculair.baken.data.runtime.TurnFailureNotices
import ca.oculair.baken.data.runtime.delivery.INPUT_REFUSED_TURN_ENDING_KIND
import ca.oculair.baken.data.runtime.isTurnAlreadyActiveMessage
import ca.oculair.baken.data.transport.BridgeTurnStatus
import ca.oculair.baken.data.transport.WsTimelineEvent
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The terminal of a send the wrapper bounced because ANOTHER client (a second
 * device) already runs a turn in the same conversation. The engine's lease is per conversation, so
 * this device's send never started: it gets an initiator-only busy error and a failed terminal.
 * Nothing was delivered, so the send can wait and go again.
 *
 * A refused `input_accepted` arrives as the engine's failed lifecycle, whose text was already replaced by fixed
 * copy: [INPUT_REFUSED_TURN_ENDING_KIND] proves that it was not delivered and can be sent again under its id.
 */
internal fun isOtherClientBusyRejection(
    status: BridgeTurnStatus,
    bufferedErrorMessage: String?,
    bufferedErrorKind: String?,
    deliveredAssistantContent: Boolean,
): Boolean = status is BridgeTurnStatus.Failed &&
    !deliveredAssistantContent &&
    (
        bufferedErrorKind == INPUT_REFUSED_TURN_ENDING_KIND ||
            bufferedErrorMessage == OTHER_CLIENT_BUSY_CODE || isTurnAlreadyActiveMessage(bufferedErrorMessage)
        )

/** [send] when its terminal is [isOtherClientBusyRejection]: it never started and can wait. */
internal fun otherClientBounce(
    send: QueuedChatSend?,
    status: BridgeTurnStatus,
    owner: ConversationTurnState,
): QueuedChatSend? = send?.takeIf {
    isOtherClientBusyRejection(status, owner.bufferedErrorMessage, owner.bufferedErrorKind, owner.deliveredAssistantContent)
}

/** The error code the Iroh mapper gives a busy rejection (buffered when the message is blank). */
private const val OTHER_CLIENT_BUSY_CODE = "iroh_turn_engine_busy"

/**
 * When a queue held for another client's turn tries again.
 *
 * The usual release is a signal: a terminal this device does not own (the other client's turn
 * ending). This timer is the backstop for a turn whose end this device never sees. Each retry that
 * bounces again waits longer, up to [Backoff.maxMs]; a turn of this device's own that ends resets it.
 */
internal class OtherClientHold(
    private val scope: CoroutineScope,
    private val backoff: Backoff,
    private val onElapsed: suspend (QueueConversationId) -> Unit,
) {
    data class Backoff(val initialMs: Long = INITIAL_RETRY_MS, val maxMs: Long = MAX_RETRY_MS) {
        fun delayMs(attempt: Int): Long {
            var waitMs = initialMs.coerceAtMost(maxMs)
            var remaining = attempt
            while (remaining > 0 && waitMs < maxMs) {
                waitMs = if (waitMs > maxMs / 2) maxMs else waitMs * 2
                remaining--
            }
            return waitMs
        }
    }

    private val lock = SynchronizedObject()
    private val timers = HashMap<QueueConversationId, Job>()
    private val attempts = HashMap<QueueConversationId, Int>()
    private val endingAttempts = HashMap<QueueConversationId, Int>()

    /** Arms (or re-arms) the backstop retry for [conversationId]; each re-arm waits longer. */
    fun schedule(conversationId: QueueConversationId, ownTurnEnding: Boolean = false) {
        synchronized(lock) {
            timers.remove(conversationId)?.cancel()
            val waitMs = nextWaitMs(conversationId, ownTurnEnding)
            timers[conversationId] = scope.launch {
                delay(waitMs.milliseconds)
                synchronized(lock) { timers.remove(conversationId) }
                onElapsed(conversationId)
            }
        }
    }

    /**
     * This device's own turn is only just ending on the host: a few short retries, then the ladder
     * for another client's turn. Guarded by [lock].
     */
    private fun nextWaitMs(conversationId: QueueConversationId, ownTurnEnding: Boolean): Long {
        val ending = endingAttempts[conversationId] ?: 0
        if (ownTurnEnding && ending < ENDING_TURN_RETRIES) {
            endingAttempts[conversationId] = ending + 1
            return ENDING_TURN_BACKOFF.delayMs(ending)
        }
        val attempt = attempts[conversationId] ?: 0
        attempts[conversationId] = attempt + 1
        return backoff.delayMs(attempt)
    }

    /** The hold was released by a signal: the backstop is no longer needed. */
    fun cancel(conversationId: QueueConversationId) {
        synchronized(lock) { timers.remove(conversationId)?.cancel() }
    }

    /** A turn of this device's own ended: the conversation is not someone else's any more. */
    fun reset(conversationId: QueueConversationId) {
        synchronized(lock) {
            attempts.remove(conversationId)
            endingAttempts.remove(conversationId)
        }
    }

}

private const val INITIAL_RETRY_MS = 2_000L
private const val MAX_RETRY_MS = 30_000L
private const val ENDING_TURN_RETRIES = 3
private val ENDING_TURN_BACKOFF = OtherClientHold.Backoff(initialMs = 100L, maxMs = 400L)

/**
 * Keeps the "queued on server" mark of a sent message. The App Server parks
 * this device's input behind a previous turn ([WsTimelineEvent.TurnQueued]); a dequeue start or live
 * frame of this device's own turn releases the mark, with its identified terminal as a backstop.
 */
internal class ServerQueueMarks(
    private val queue: ChatSendQueue,
    private val sendOfTurn: (String) -> QueuedChatSend?,
    private val sendOfConversation: (String) -> QueuedChatSend?,
) {
    private val lock = SynchronizedObject()

    /** Conversations where this device's own turn was cancelled and may still be finishing. */
    private val stoppingOwnTurn = HashSet<QueueConversationId>()
    private val startedOwnTurns = HashMap<QueueConversationId, QueuedSendId>()

    /** Retains the locally submitted predecessor before acceptance replaces its conversation state. */
    fun rememberOwnTurn(send: QueuedChatSend?) {
        send?.let { synchronized(lock) { startedOwnTurns[it.conversationId] = it.id } }
    }

    /**
     * This device's send waits in the App Server queue: behind its own just-stopped turn when one
     * is still winding down there, or behind a locally submitted previous response. Without local
     * predecessor evidence the queue keeps its other-client classification.
     */
    fun markQueuedOnServer(event: WsTimelineEvent.TurnQueued) {
        val send = sendOfTurn(event.turnId) ?: sendOfConversation(event.conversationId) ?: return
        val behind = synchronized(lock) {
            val previous = startedOwnTurns[send.conversationId]
            // A delayed/repeated queue notice cannot re-park an input already observed starting.
            if (previous == send.id) return
            when {
                send.conversationId in stoppingOwnTurn -> ServerQueueBlocker.OwnStoppingTurn
                previous != null -> ServerQueueBlocker.OwnRunningTurn
                else -> ServerQueueBlocker.OtherClient
            }
        }
        queue.markQueuedOnServer(send, behind)
    }

    /**
     * The notice for a turn of this device's own that ended cancelled; its
     * run may still be winding down on the server, so a send queued next waits for it, not for
     * another device ([markQueuedOnServer]).
     */
    fun cancelledTerminalNotice(send: QueuedChatSend?): TurnFailureNotice {
        send?.let { synchronized(lock) { stoppingOwnTurn += it.conversationId } }
        return TurnFailureNotices.forCancelledTerminal()
    }

    /** A live frame of this device's own turn: a send the server had queued has started. */
    fun onOwnTurnFrame(event: WsTimelineEvent.MessageDelta) {
        if (event.isReplay || event.message is UserMessage) return
        val send = event.turnId?.let(sendOfTurn) ?: return
        synchronized(lock) { stoppingOwnTurn -= send.conversationId }
        rememberOwnTurn(send)
        release(TurnTail(event.turnId, event.message.runId))
    }

    /** A start after queueing releases the mark; the transport's pre-acceptance start does not. */
    fun onTurnStarted(event: WsTimelineEvent.TurnStarted) {
        if (event.isReplay) return
        if (sendOfConversation(event.conversationId) == null) {
            val conversation = QueueConversationId(event.conversationId)
            synchronized(lock) {
                startedOwnTurns -= conversation
                stoppingOwnTurn -= conversation
            }
        }
        release(TurnTail(event.turnId, event.runId))
    }

    /** Exact local-turn or client-message identity proves this queued input has started or ended. */
    fun release(tail: TurnTail) {
        val send = tail.turnId?.let(sendOfTurn) ?: return
        if (queue.queueFor(send.conversationId).queuedOnServer?.id != send.id) return
        synchronized(lock) { stoppingOwnTurn -= send.conversationId }
        rememberOwnTurn(send)
        queue.clearQueuedOnServer(send.conversationId)
    }
}
