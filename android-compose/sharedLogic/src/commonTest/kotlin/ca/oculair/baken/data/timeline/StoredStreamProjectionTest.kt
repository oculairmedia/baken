package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.data.timeline.snapshot.TimelineSnapshotCodec
import ca.oculair.baken.ui.chat.render.ChatTimelineProjector
import ca.oculair.baken.ui.chat.render.ChatUiState
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoredStreamProjectionTest {
    private val stored = """
        {"scope":{"backendId":"backend","conversationId":"conversation"},"revision":7,
         "events":[{"position":1,"otid":"server-reply","serverId":"reply","messageType":"ASSISTANT",
                    "content":"Good","dateIso":"2026-04-19T06:00:00Z","runId":"run","seqId":1}]}
    """.trimIndent()
    private val projector = ChatTimelineProjector()
    private var timeline = TimelineSnapshotCodec.storedEnvelopeToTimeline(assertNotNull(TimelineSnapshotCodec.decode(stored)))
    private var pending = persistentMapOf<String, ToolReturnMessage>()

    private fun render() = projector.project(
        timeline, projector.olderPrefixFor(timeline.conversationId), ChatUiState(), isActiveRunStreaming = true,
    )

    private fun ingest(frame: LettaMessage): TimelineReducerOutput {
        val output = reduceStreamFrame(TimelineReducerInput(timeline, frame, pending))
        timeline = output.next
        pending = output.updatedPendingToolReturnsByCallId
        return output
    }

    @Test
    fun restoredReplyGrowsInPlaceAndIgnoresAPrefixReplay() {
        assertEquals("Good", render().ui.single().content)
        ingest(AssistantMessage(id = "reply", contentRaw = JsonPrimitive("Good morning"), runId = "run", seqId = 2))
        val grown = render().ui.single()
        assertEquals("reply", grown.id)
        assertEquals("Good morning", grown.content)
        ingest(AssistantMessage(id = "replay", contentRaw = JsonPrimitive("Good"), runId = "run"))
        val replay = render()
        assertEquals(grown, replay.ui.single())
        assertTrue(replay.noChange)
    }

    @Test
    fun earlyAndImmediateResultsBelongToTheirOwnCallsAfterRestore() {
        assertNull(ingest(returned("b", "second")).notification)
        assertEquals(setOf("b"), pending.keys)
        assertEquals("Good", render().ui.single().content)
        val calls = listOf("a", "b").map { ToolCall(toolCallId = it, name = "Bash", arguments = "{}") }
        ingest(ToolCallMessage(id = "tools", toolCalls = calls))
        assertTrue(pending.isEmpty())
        assertEquals(listOf(null, "second"), render().ui.last().toolCalls.orEmpty().map { it.result })
        val output = ingest(returned("a", "first"))
        assertEquals(PendingIngestNotification("tools", "tool_return_message", "first"), output.notification)
        val rows = render().ui
        assertEquals(listOf("reply", "tools"), rows.map { it.id })
        assertEquals(listOf("first", "second"), rows.last().toolCalls.orEmpty().map { it.result })
    }

    private fun returned(id: String, body: String) = ToolReturnMessage(
        id = "return-$id", toolCallId = id, toolReturnRaw = JsonPrimitive(body), status = "success",
    )
}
