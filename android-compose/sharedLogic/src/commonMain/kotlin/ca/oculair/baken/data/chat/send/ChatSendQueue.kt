package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import ca.oculair.baken.data.model.MessageContentPart
import kotlin.jvm.JvmInline
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** A queued message's identity — the otid it is sent with once it runs. */
@JvmInline
value class QueuedSendId(val value: String)

/** The conversation a queue belongs to. */
@JvmInline
value class QueueConversationId(val value: String)

/** One message the user sent while its conversation had a turn running. */
data class QueuedChatSend(
    val id: QueuedSendId,
    val conversationId: QueueConversationId,
    val text: String,
    val attachments: List<MessageContentPart.Image> = emptyList(),
    val attempt: Long = 0,
    /** Local operation, distinct from message text. */
    val kind: QueuedKind = QueuedKind.Message,
    /** A failed operation remains visible in its original position. */
    val failure: String? = null,
    /** True while the move is committed or awaiting reattachment. */
    val executing: Boolean = false,
)

/**
 * The messages waiting for one conversation, in the order they will run.
 *
 * [paused] mirrors the App Server's own queue after an `abort_message`: a Stop holds what is
 * queued instead of running it, until the user resumes, sends again, or pushes one item through.
 */
data class ConversationSendQueue(
    val items: List<QueuedChatSend> = emptyList(),
    val paused: Boolean = false,
    /**
     * Another client (a second device) runs this conversation's turn, and
     * the head bounced off it. The queue waits for that turn to end instead of failing.
     */
    val heldByOtherClient: Boolean = false,
    /**
     * This device's send already went out, and the App Server parked it in
     * its own queue behind another client's turn. Shown, not run: it leaves once it starts.
     */
    val queuedOnServer: QueuedChatSend? = null,
    /** What [queuedOnServer] waits behind. */
    val queuedOnServerBehind: ServerQueueBlocker = ServerQueueBlocker.OtherClient,
) {
    val isEmpty: Boolean get() = items.isEmpty() && queuedOnServer == null

    /** 1-based run position of [id], or null when it is not queued here. */
    fun positionOf(id: QueuedSendId): Int? = items.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.plus(1)

    fun without(id: QueuedSendId): ConversationSendQueue = copy(items = items.filterNot { it.id == id })

    /** [id] first, everything it jumps behind it in original order; unchanged when absent. */
    fun promoted(id: QueuedSendId): ConversationSendQueue {
        val item = items.firstOrNull { it.id == id } ?: return this
        return copy(items = listOf(item) + items.filterNot { it.id == id })
    }
}

/** Every conversation's queue; an empty queue has no entry. */
typealias SendQueues = Map<QueueConversationId, ConversationSendQueue>

/**
 * The client-held send queue, per conversation, unbounded.
 *
 * Only the queue's shape lives here; [QueuedSendDriver] owns admission and drain policy through
 * the coordinator's existing turn adapter. Every mutation is one atomic [MutableStateFlow.update],
 * so the UI always sees a consistent order.
 */
internal class ChatSendQueue {
    private val receipts = MutableStateFlow<Map<QueuedSendId, Pair<() -> Unit, () -> Unit>>>(emptyMap())

    fun watch(key: QueuedSendId, receipt: Pair<() -> Unit, () -> Unit>) {
        receipts.update { it + (key to receipt) }
    }

    fun dispatched(key: QueuedSendId) {
        receipts.getAndUpdate { it - key }[key]?.first?.invoke()
    }

    fun refuse(key: QueuedSendId) {
        // A suspended follow-up has a receipt but no queue entry. Its outcome owns that receipt.
        if (key !in receipts.value || remove(key) == null) return
        receipts.getAndUpdate { it - key }[key]?.second?.invoke()
    }

    fun retireDrafts() {
        receipts.value.keys.toList().forEach(::refuse)
    }

    fun forget(key: QueuedSendId) {
        receipts.update { it - key }
    }

    private val _state = MutableStateFlow<SendQueues>(emptyMap())
    val state: StateFlow<SendQueues> = _state.asStateFlow()

    fun queueFor(conversationId: QueueConversationId): ConversationSendQueue = _state.value[conversationId] ?: EMPTY

    fun hasItems(conversationId: QueueConversationId): Boolean = !queueFor(conversationId).isEmpty

    /** Appends [item] behind everything already queued for its conversation; returns its position. */
    fun enqueue(item: QueuedChatSend): Int =
        updateQueue(item.conversationId) { it.copy(items = it.items + item) }.items.size.also { receipts.value[item.id]?.first?.invoke() }

    /** The conversation that holds [id], if any. */
    fun conversationOf(id: QueuedSendId): QueueConversationId? =
        _state.value.entries.firstOrNull { (_, queue) -> queue.positionOf(id) != null }?.key

    /** Removes [id] wherever it is queued; returns the removed item. */
    fun remove(id: QueuedSendId): QueuedChatSend? {
        val conversationId = conversationOf(id) ?: return null
        val removed = queueFor(conversationId).items.firstOrNull { it.id == id }
        updateQueue(conversationId) { it.without(id) }
        return removed
    }

    /** Moves [id] to the head of its conversation. Returns false when [id] is not queued. */
    fun promote(id: QueuedSendId): Boolean {
        val conversationId = conversationOf(id) ?: return false
        updateQueue(conversationId) { it.promoted(id) }
        return true
    }

    /** Takes the head of [conversationId], or null when it is empty or paused. */
    fun takeNext(conversationId: QueueConversationId): QueuedChatSend? {
        var taken: QueuedChatSend? = null
        updateQueue(conversationId) { queue ->
            taken = queue.items.firstOrNull()?.takeUnless { queue.paused || queue.heldByOtherClient }
            if (taken == null) queue else queue.copy(items = queue.items.drop(1))
        }
        return taken
    }

    /** Puts [item] back at the head (a dispatch the transport did not accept). */
    fun putBack(item: QueuedChatSend) {
        updateQueue(item.conversationId) { queue ->
            if (queue.positionOf(item.id) != null) queue else queue.copy(items = listOf(item) + queue.items)
        }
    }

    /** Holds [conversationId]'s items; returns true when there was anything to hold. */
    fun pause(conversationId: QueueConversationId): Boolean {
        if (!hasItems(conversationId)) return false
        updateQueue(conversationId) { it.copy(paused = true) }
        return true
    }

    /** Pauses every conversation that has queued items; returns those conversations. */
    fun pauseAll(): List<QueueConversationId> =
        _state.getAndUpdate { all -> all.mapValues { (_, queue) -> queue.copy(paused = true) } }.keys.toList()

    fun resume(conversationId: QueueConversationId) {
        updateQueue(conversationId) { it.copy(paused = false) }
    }

    fun isPaused(conversationId: QueueConversationId): Boolean = queueFor(conversationId).paused

    /** [item] bounced off another client's turn; it waits at the head. */
    fun holdForOtherClient(item: QueuedChatSend) {
        updateQueue(item.conversationId) { queue ->
            val items = if (queue.positionOf(item.id) != null) queue.items else listOf(item) + queue.items
            queue.copy(items = items, heldByOtherClient = true)
        }
    }

    /** Ends an other-client hold; returns true when [conversationId] was held. */
    fun releaseOtherClientHold(conversationId: QueueConversationId): Boolean {
        if (!queueFor(conversationId).heldByOtherClient) return false
        updateQueue(conversationId) { it.copy(heldByOtherClient = false) }
        return true
    }

    /** Conversations waiting for another client's turn to end. */
    fun heldConversations(): List<QueueConversationId> =
        _state.value.filterValues { it.heldByOtherClient }.keys.toList()

    /** [item] was sent and now waits in the App Server's queue. */
    fun markQueuedOnServer(item: QueuedChatSend, behind: ServerQueueBlocker = ServerQueueBlocker.OtherClient) {
        updateQueue(item.conversationId) { it.copy(queuedOnServer = item, queuedOnServerBehind = behind) }
    }

    /** [conversationId]'s server-queued send started or ended; returns true when one was shown. */
    fun clearQueuedOnServer(conversationId: QueueConversationId): Boolean {
        if (queueFor(conversationId).queuedOnServer == null) return false
        updateQueue(conversationId) { it.copy(queuedOnServer = null, queuedOnServerBehind = ServerQueueBlocker.OtherClient) }
        return true
    }

    /** Update an item in place, atomically pausing on failure. */
    internal fun replace(item: QueuedChatSend) {
        updateQueue(item.conversationId) { queue ->
            queue.copy(
                items = queue.items.map { if (it.id == item.id) item else it },
                paused = queue.paused || item.failure != null,
            )
        }
    }

    private fun updateQueue(
        conversationId: QueueConversationId,
        transform: (ConversationSendQueue) -> ConversationSendQueue,
    ): ConversationSendQueue {
        var result = EMPTY
        _state.update { all ->
            val next = transform(all[conversationId] ?: EMPTY)
            result = next
            if (next.isEmpty) all - conversationId else all + (conversationId to next)
        }
        return result
    }

    private companion object {
        val EMPTY = ConversationSendQueue()
    }
}

/**
 * What a send parked in the App Server's queue waits behind. The server
 * says only that the input is queued; local send evidence distinguishes this device's previous
 * response, including a stopped run that can take a while to wind down.
 */
enum class ServerQueueBlocker {
    /** Another client (a second device) runs the conversation's turn. */
    OtherClient,

    /** This device's own turn, stopped, still finishing on the server. */
    OwnStoppingTurn,

    /** This device's previously submitted response is still running or winding down. */
    OwnRunningTurn,
}
