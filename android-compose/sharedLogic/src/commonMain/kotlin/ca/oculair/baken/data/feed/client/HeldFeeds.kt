package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.launch
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal interface FeedBackend {
    val backend: String?
    val feeds: HeldFeeds?
}

internal class FeedImage(agent: AgentId, journal: ConversationId) {
    val window = FeedWindow()
    val follower = FeedFollower()
    val projector = FeedRowProjector(agent, journal)
    val turns = FeedOpenTurns(AppServerRuntimeScope(agent.value, journal.value))
    var rows = emptyList<ChatRenderItem>()
    var bytes = 0L
}

/** Only detached images cross the lock. A replaced lease cannot write back after logout or a newer open. */
internal class HeldFeeds(scope: kotlinx.coroutines.CoroutineScope) : SynchronizedObject() {
    private companion object {
        const val COUNT = 8
        const val BYTES = 48L * 1024 * 1024
    }
    data class Key(val backend: String, val agent: AgentId, val conversation: ConversationId)
    private val pressure = lazy {
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            ca.oculair.baken.data.platform.MemoryPressure.levels.collect { clear() }
        }
    }
    private var retired = false
    private val slots = linkedMapOf<Key, Lease>()

    inner class Lease(val key: Key, var image: FeedImage?) {
        fun release(image: FeedImage) = this@HeldFeeds.release(this, image)
    }

    fun take(backend: String, agent: AgentId, conversation: ConversationId): Pair<Lease, FeedImage?> = synchronized(this) {
        if (!retired) pressure.value
        val key = Key(backend, agent, conversation)
        val old = slots.remove(key)
        Lease(key, null).also { slots[key] = it }.let { it to old?.image }
    }

    fun release(lease: Lease, image: FeedImage) {
        if (image.follower.cursor != null) {
            if (!synchronized(this) { isCurrent(lease) }) return dropped("invalidated")
            image.bytes = image.projector.estimatedBytes() + image.window.estimatedBytes()
        }
        synchronized(this) { store(lease, image) }
    }

    private fun dropped(reason: String) {
        Telemetry.event("FeedTimeline", "image.dropped", "reason" attr reason)
    }

    private fun store(lease: Lease, image: FeedImage) {
        if (!isCurrent(lease)) return dropped("invalidated")
        slots.remove(lease.key)
        val refusal = refusal(image)
        if (refusal != null) return dropped(refusal)
        lease.image = image
        slots[lease.key] = lease
        trim()
    }

    /** False once the session ended or a newer open took the chat over. */
    private fun isCurrent(lease: Lease): Boolean {
        if (retired) return false
        return pressure.value.isActive && slots[lease.key] === lease
    }

    /** Why [image] is not worth keeping, or null. */
    private fun refusal(image: FeedImage): String? = when {
        image.follower.cursor == null -> "no_cursor"
        image.bytes > BYTES -> "bytes"
        else -> null
    }

    private fun trim() {
        var count = 0
        var bytes = 0L
        for (lease in slots.values) {
            val image = lease.image ?: continue
            count++
            bytes += image.bytes
        }
        val oldest = slots.values.iterator()
        while (count > COUNT || bytes > BYTES) {
            val image = oldest.next().image ?: continue
            dropped(if (count > COUNT) "count" else "bytes")
            count--
            bytes -= image.bytes
            oldest.remove()
        }
    }

    fun close() = synchronized(this) {
        retired = true
        if (pressure.isInitialized()) pressure.value.cancel()
        slots.clear()
    }

    fun clear() = synchronized(this) { slots.clear() }
}
