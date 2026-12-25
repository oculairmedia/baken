package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal interface FeedBackend {
    val backend: Any
}

internal class FeedImage(agent: AgentId, journal: ConversationId) {
    val follower = FeedFollower()
    val projector = FeedRowProjector(agent, journal)
    val turns = FeedOpenTurns(AppServerRuntimeScope(agent.value, journal.value))
    var rows = emptyList<ChatRenderItem>()
    var bytes = 0L
}

/** Only detached images cross the lock. A replaced lease cannot write back after logout or a newer open. */
internal object HeldFeeds : SynchronizedObject() {
    private const val COUNT = 8
    private const val BYTES = 16L * 1024 * 1024
    private val slots = linkedMapOf<Triple<Any, AgentId, ConversationId>, Lease>()

    class Lease(val key: Triple<Any, AgentId, ConversationId>, var image: FeedImage?)

    fun take(link: FeedLink, agent: AgentId, conversation: ConversationId): Lease = synchronized(this) {
        val key = Triple((link as? FeedBackend)?.backend ?: link, agent, conversation)
        val old = slots.remove(key)
        Lease(key, old?.image).also { slots[key] = it }
    }

    fun release(lease: Lease, image: FeedImage) = synchronized(this) {
        if (slots[lease.key] === lease) {
            slots.remove(lease.key)
            if (image.follower.cursor != null && image.bytes <= BYTES) {
                lease.image = image
                slots[lease.key] = lease
                trim()
            }
        }
    }

    private fun trim() {
        val idle = slots.values.filter { it.image != null }.toMutableList()
        while (idle.size > COUNT || idle.sumOf { checkNotNull(it.image).bytes } > BYTES) {
            slots.remove(idle.removeAt(0).key)
        }
    }

    fun clear() = synchronized(this) { slots.clear() }
}
