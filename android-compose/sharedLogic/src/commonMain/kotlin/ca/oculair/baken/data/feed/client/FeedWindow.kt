package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedCursor
import ca.oculair.baken.data.feed.wire.FeedPage
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.timeline.keyedByOwnRecords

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

internal class FeedSnapshotFacts(
    val replaced: Boolean,
    val compacted: Boolean,
    val returns: Map<String, ToolReturnMessage> = emptyMap(),
)

/** Newest first. The archive pager starts strictly before the oldest row in its original window. */
internal class FeedWindow {
    private companion object {
        const val MAX_CARRIED_ROWS = 256
        const val MIN_OVERLAP = 2
    }

    private var split: ChatRenderItem.RunBlock? = null
    private var older = emptyList<ChatRenderItem>()
    private var byteEstimate: Long? = null
    var disconnected = false
        private set

    fun rows(
        previous: List<ChatRenderItem>,
        fresh: List<ChatRenderItem>,
        snapshot: FeedSnapshotFacts,
    ): List<ChatRenderItem> {
        if (snapshot.replaced) split = if (snapshot.compacted) splitRun(previous, fresh.lastOrNull()) else null
        val projected = completeRun(fresh, snapshot.returns)
        disconnected = false
        if (snapshot.replaced) {
            older = if (snapshot.compacted) prefix(previous, projected, fresh.lastOrNull()) else emptyList()
            byteEstimate = null
            disconnected = (older.lastOrNull() ?: projected.lastOrNull())?.key != previous.lastOrNull()?.key
        }
        if (older.isEmpty()) return projected
        val keys = projected.mapTo(HashSet()) { it.key }
        val retained = older.filterNot { it.key in keys }
        if (retained.size != older.size) {
            older = retained
            byteEstimate = null
        }
        return projected + older
    }

    private fun completeRun(
        fresh: List<ChatRenderItem>,
        returns: Map<String, ToolReturnMessage>,
    ): List<ChatRenderItem> {
        val block = split ?: return fresh
        val tail = fresh.lastOrNull() ?: return fresh
        val messages = tail.messagesInOrder()
        if (messages.first().runId != block.runId) return fresh
        val retained = block.retainMessages(messages.associateBy { it.id }, returns)
        val ids = retained.mapTo(HashSet()) { it.first.id }
        val appended = when (tail) {
            is ChatRenderItem.RunBlock -> tail.messages
            is ChatRenderItem.Single -> listOf(tail.message to tail.groupPosition)
        }.filterNot { it.first.id in ids }
        val completed = block.copy(messages = retained + appended).keyedByOwnRecords()
        return fresh.dropLast(1) + completed
    }

    fun estimatedBytes(): Long = byteEstimate ?: (older.sumOf { it.estimatedBytes() } + (split?.estimatedBytes() ?: 0L))
        .also { byteEstimate = it }

    private fun ChatRenderItem.estimatedBytes(): Long =
        4096L + messagesInOrder().sumOf { 2L * it.toString().length }

    private fun hasSplitOverlap(tail: ChatRenderItem?): Boolean {
        val old = split?.messagesInOrder()?.map { it.id } ?: return false
        val ids = tail?.messagesInOrder()?.map { it.id } ?: return false
        val surviving = old.dropWhile { it != ids.first() }
        return surviving.size >= MIN_OVERLAP && ids.take(surviving.size) == surviving
    }

    private fun prefix(
        previous: List<ChatRenderItem>,
        projected: List<ChatRenderItem>,
        tail: ChatRenderItem?,
    ): List<ChatRenderItem> {
        // A positive base can also mean eviction. A single reused key cannot establish continuity.
        val index = previous.indexOfFirst { it.key == projected.lastOrNull()?.key }
        val overlap = index + 1
        // A split run can establish the same overlap through two surviving message identities.
        if (overlap < MIN_OVERLAP && !hasSplitOverlap(tail)) return emptyList()
        if (previous.take(overlap).map { it.key } != projected.takeLast(overlap).map { it.key }) {
            return emptyList()
        }
        // An evicted approval is no longer evidence of a pending decision.
        return previous.drop(overlap).take(MAX_CARRIED_ROWS).takeWhile { row ->
            row.messagesInOrder().none { it.approvalRequest != null }
        }
    }
}

/** The run key itself includes the oldest message ID, so it changes when retention cuts a run. */
private fun splitRun(previous: List<ChatRenderItem>, tail: ChatRenderItem?): ChatRenderItem.RunBlock? {
    val first = tail?.messagesInOrder()?.firstOrNull() ?: return null
    return previous.filterIsInstance<ChatRenderItem.RunBlock>().firstOrNull { block ->
        block.runId == first.runId && block.messages.drop(1).any { it.first.id == first.id }
    }
}

private fun UiMessage.withReturns(returns: Map<String, ToolReturnMessage>): UiMessage {
    val calls = toolCalls ?: return this
    return copy(toolCalls = calls.map { call ->
        val receipt = returns[call.toolCallId]
        if (receipt == null) call else call.copy(result = receipt.toolReturn.funcResponse, status = receipt.status)
    })
}

private fun ChatRenderItem.RunBlock.retainMessages(
    updates: Map<String, UiMessage>,
    returns: Map<String, ToolReturnMessage>,
) = messages.mapNotNull { (old, position) ->
    val current = updates[old.id] ?: old.takeUnless { it.approvalRequest != null }
    current?.let { it.withReturns(returns) to position }
}
