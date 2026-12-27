package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedCursor
import ca.oculair.baken.data.feed.wire.FeedPage

/** Leave the live cursor and reducer untouched until the whole replacement is available. */
internal suspend fun readPublication(
    cursor: FeedCursor?,
    visible: Boolean,
    read: suspend (FeedCursor?) -> FeedPage?,
): FeedPage? {
    val first = read(cursor) ?: return null
    return if (visible) first.completeSnapshot(read) else first
}

private suspend fun FeedPage.completeSnapshot(read: suspend (FeedCursor) -> FeedPage?): FeedPage? {
    if (mode != ConversationFeedWire.MODE_SNAPSHOT || !hasMore) return this
    var snapshot = this
    var page = this
    val collected = entries.toMutableList()
    while (page.hasMore) {
        page = read(page.cursor) ?: return null
        if (page.mode == ConversationFeedWire.MODE_SNAPSHOT) {
            snapshot = page
            collected.clear()
        }
        collected.addAll(page.entries)
    }
    return snapshot.copy(entries = collected, cursor = page.cursor, headSeq = page.headSeq, hasMore = false)
}

/** Newest first. The archive pager starts strictly before the oldest row in its original window. */
internal class FeedWindow {
    private companion object {
        const val MAX_CARRIED_ROWS = 256
        const val MIN_OVERLAP = 2
    }

    private var older = emptyList<ChatRenderItem>()
    var disconnected = false
        private set

    fun rows(
        previous: List<ChatRenderItem>,
        projected: List<ChatRenderItem>,
        replaced: Boolean,
        compacted: Boolean,
    ): List<ChatRenderItem> {
        disconnected = false
        if (replaced) {
            older = if (compacted) prefix(previous, projected) else emptyList()
            disconnected = (older.lastOrNull() ?: projected.lastOrNull())?.key != previous.lastOrNull()?.key
        }
        if (older.isEmpty()) return projected
        val keys = projected.mapTo(HashSet()) { it.key }
        older = older.filterNot { it.key in keys }
        return projected + older
    }

    fun estimatedBytes(): Long = older.sumOf { row ->
        4096L + row.messagesInOrder().sumOf { 2L * it.toString().length }
    }

    private fun prefix(previous: List<ChatRenderItem>, projected: List<ChatRenderItem>): List<ChatRenderItem> {
        // A positive base can also mean eviction. A single reused key cannot establish continuity.
        val index = previous.indexOfFirst { it.key == projected.lastOrNull()?.key }
        val overlap = index + 1
        if (overlap < MIN_OVERLAP || previous.take(overlap).map { it.key } != projected.takeLast(overlap).map { it.key }) {
            return emptyList()
        }
        // An evicted approval is no longer evidence of a pending decision.
        return previous.drop(overlap).take(MAX_CARRIED_ROWS).takeWhile { row ->
            row.messagesInOrder().none { it.approvalRequest != null }
        }
    }
}
