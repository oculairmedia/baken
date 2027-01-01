package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A previously persisted foreign delta must not reintroduce a child row during feed replay. */
class FeedRowScopeTest {
    @Test
    fun heldEstimateUpdatesAfterNewRowsAndReset() {
        val projector = FeedRowProjector(AgentId("parent"), ConversationId("conversation"))
        val empty = projector.estimatedBytes()
        projector.apply(entry(null))
        val first = projector.estimatedBytes()
        assertTrue(first > empty)
        assertEquals(first, projector.estimatedBytes())
        val large = "x".repeat(10_000)
        projector.apply(entry(null, id = "large", body = large).copy(seq = 2))
        assertTrue(projector.estimatedBytes() > first + large.length)
        projector.reset(replaying = true)
        assertEquals(empty, projector.estimatedBytes())
    }

    @Test
    fun foreignIdentitiesAreDroppedButIdentityFreeParentRowsStillProject() {
        val projector = FeedRowProjector(AgentId("parent"), ConversationId("conversation"))
        listOf("agent_id", "session_id", "conversation_id").forEach { field ->
            assertTrue(projector.apply(entry(field)).isEmpty())
        }
        assertEquals(1, projector.apply(entry(null)).size)
    }

    private fun entry(identityField: String?, id: String = "message-${identityField ?: "parent"}", body: String = "hello") = FeedDelta(
        epoch = 1, seq = 1, kind = ConversationFeedWire.KIND_STREAM_DELTA, turn = "turn",
        payload = buildJsonObject {
            put("message_type", "assistant_message")
            put("id", id)
            put("content", body)
            put("turn_id", "turn")
            put("logical_message_id", id)
            identityField?.let { put(it, "child") }
        },
    )
}
