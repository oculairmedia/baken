package ca.oculair.baken.desktop.data

import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.MessageCreateRequest
import ca.oculair.baken.data.timeline.TimelineBodyPointer
import ca.oculair.baken.data.timeline.TimelineBoundedStore
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineDurableCheckpoint
import ca.oculair.baken.data.timeline.TimelineDurableDeleteReason
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.data.timeline.TimelineMetadataPage
import ca.oculair.baken.data.timeline.TimelinePageKey
import ca.oculair.baken.data.timeline.TimelineReadPosition
import ca.oculair.baken.data.timeline.TimelineStoreReader
import ca.oculair.baken.data.timeline.TimelineStoreTransaction
import ca.oculair.baken.data.timeline.TimelineStoredRecord
import ca.oculair.baken.data.timeline.TimelineStreamFrame
import ca.oculair.baken.data.timeline.TimelineToolIndexEntry
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.flow.Flow

/**
 * An empty durable ledger. Every read answers "nothing stored", so any row a test observes had to
 * come from the live overlay or from a write the test itself made.
 */
internal class EmptyTimelineStore : TimelineBoundedStore {
    private val evidence = mutableMapOf<String, ByteArray>()
    private val tools = mutableMapOf<String, TimelineToolIndexEntry>()
    private var sweepGeneration = 0L
    private val reader = object : TimelineStoreTransaction {
        override suspend fun toolCall(callId: String) = tools[callId]
        override suspend fun unresolvedTools(afterCallId: String?, maxRows: Int): List<TimelineToolIndexEntry> {
            require(maxRows > 0)
            return tools.values.asSequence()
                .filter { it.owner != null && !it.returned && (afterCallId == null || it.callId > afterCallId) }
                .sortedBy { it.callId }.take(maxRows).toList()
        }
        override suspend fun toolSweepGeneration() = sweepGeneration
        override suspend fun putToolCall(entry: TimelineToolIndexEntry) { tools[entry.callId] = entry }
        override suspend fun setToolSweepGeneration(next: Long) {
            require(next >= sweepGeneration)
            sweepGeneration = next
        }
        override suspend fun checkpoint() = TimelineDurableCheckpoint(0, null, false)
        override suspend fun locate(identity: TimelineMessageId): TimelinePageKey? = null
        override suspend fun metadata(position: TimelineReadPosition, maxRows: Int) =
            TimelineMetadataPage(emptyList(), null, null, 0)
        override suspend fun body(pointer: TimelineBodyPointer, offset: Long, maxBytes: Int): ByteArray = error("No body")
        override suspend fun evidence(key: String, maxBytes: Int): ByteArray? = evidence[key]
        override suspend fun put(record: TimelineStoredRecord) = error("Unexpected write")
        override suspend fun putEvidence(key: String, value: ByteArray) { evidence[key] = value }
        override suspend fun deleteEvidence(key: String) { evidence.remove(key) }
        override suspend fun cursor(continuation: TimelineContinuation?, hasMore: Boolean) = Unit
        override suspend fun nextRevision() = 1L
        override suspend fun delete(identity: TimelineMessageId, reason: TimelineDurableDeleteReason) = Unit
    }
    override suspend fun <T> read(scope: TimelineScope, block: suspend TimelineStoreReader.() -> T) = block(reader)
    override suspend fun <T> transaction(scope: TimelineScope, block: suspend TimelineStoreTransaction.() -> T) = block(reader)
}

/**
 * Fails every call. Opening a presentation must not touch the network, so a test that starts
 * fetching fails loudly here instead of silently passing against a fake page.
 */
internal object NoTimelineTransport : TimelineTransport {
    override suspend fun listConversationMessagePage(
        request: ca.oculair.baken.data.timeline.TimelineRemotePageRequest,
        progress: ca.oculair.baken.data.timeline.TimelinePageProgress?,
    ) = error("Presentation must not eagerly fetch")
    override suspend fun sendConversationMessage(conversationId: ConversationId, request: MessageCreateRequest): Flow<LettaMessage> =
        error("No send")
    override suspend fun streamConversation(conversationId: ConversationId): Flow<TimelineStreamFrame> = error("No stream")
    override suspend fun listConversationMessages(
        conversationId: ConversationId, limit: Int?, after: String?, order: String?,
    ): List<LettaMessage> = error("No legacy hydration")
    override suspend fun listAgentMessages(
        agentId: AgentId, limit: Int?, order: String?, conversationId: ConversationId?,
    ): List<LettaMessage> = error("No legacy hydration")
}
