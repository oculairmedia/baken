package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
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
    private const val BYTES = 48L * 1024 * 1024
    private val slots = linkedMapOf<Triple<Any, AgentId, ConversationId>, Lease>()

    class Lease(val key: Triple<Any, AgentId, ConversationId>, var image: FeedImage?)

    fun take(link: FeedLink, agent: AgentId, conversation: ConversationId): Pair<Lease, FeedImage?> = synchronized(this) {
        val key = Triple((link as? FeedBackend)?.backend ?: link, agent, conversation)
        val old = slots.remove(key)
        Lease(key, null).also { slots[key] = it }.let { it to old?.image }
    }

    fun release(lease: Lease, image: FeedImage) {
        image.bytes = image.projector.estimatedBytes()
        synchronized(this) { store(lease, image) }
    }

    private fun dropped(reason: String) {
        Telemetry.event("FeedTimeline", "image.dropped", "reason" attr reason)
    }

    private fun store(lease: Lease, image: FeedImage) {
        if (slots[lease.key] === lease) {
            slots.remove(lease.key)
            if (image.follower.cursor != null && image.bytes <= BYTES) {
                lease.image = image
                slots[lease.key] = lease
                trim()
            } else dropped(if (image.follower.cursor == null) "no_cursor" else "bytes")
        } else dropped("invalidated")
    }

    private fun trim() {
        val idle = slots.values.filter { it.image != null }.toMutableList()
        while (idle.size > COUNT || idle.sumOf { checkNotNull(it.image).bytes } > BYTES) {
            dropped(if (idle.size > COUNT) "count" else "bytes")
            slots.remove(idle.removeAt(0).key)
        }
    }

    fun clear() = synchronized(this) { slots.clear() }
}
