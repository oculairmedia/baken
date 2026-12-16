package com.letta.mobile.data.timeline

import com.letta.mobile.data.model.AssistantMessage
import com.letta.mobile.data.timeline.snapshot.StoredTimelineEvent
import com.letta.mobile.data.timeline.snapshot.TimelineSnapshotCodec
import com.letta.mobile.data.timeline.snapshot.toStoredTimelineEvent
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimelineSessionProjectionTest {
    @Test fun segmented28kReplayKeepsEveryIdentityAndStableKey() {
        val keys = mutableSetOf<String>()
        repeat(28_000) { index ->
            val id = "message-$index"
            val row = record(id)
            val projected = projectTimelineRow(row)
            assertEquals(TimelineRowReadiness.Ready, projected.readiness)
            val item = assertNotNull(projected.item)
            assertTrue(item.containsMessageId(id))
            assertTrue(keys.add(item.key))
            assertEquals(projected, projectTimelineRow(row))
            assertEquals(TimelineMessageId(id) to 1L, projected.presentedRevision)
        }
        assertEquals(28_000, keys.size)
    }

    @Test fun approvalStatusUsesSharedProjectionAndClearsOnRelease() {
        val request = com.letta.mobile.data.model.ApprovalRequestMessage(
            id = "approval", toolCall = com.letta.mobile.data.model.ToolCall(id = "call", name = "shell", arguments = "{}"),
            date = "2026-01-01T00:00:00Z",
        ).toTimelineEvent(0.0)!!
        val selection = TimelineEngineSelection(com.letta.mobile.data.timeline.snapshot.TimelineScope("b", "c"),
            TimelineSelectionGeneration(1), null)
        val fence = TimelineLiveFence(selection, TimelineRequestId("1"))
        val live = TimelineLivePublication(fence, TimelineLiveBlock(emptyList(), false, listOf(request)))
        assertTrue(live.sessionStatus().streaming)
        assertEquals(1, live.sessionStatus().approvalRequests.size)
        val settled = live.copy(block = live.block.copy(terminal = true), settlementRevision = 2)
        assertTrue(settled.sessionStatus().awaitingPresentation)
        kotlin.test.assertFalse(settled.sessionStatus().streaming)
        assertEquals(TimelineSessionStatus(), (null as TimelineLivePublication?).sessionStatus())
    }

    @Test fun incompleteAndDeferredRowsCannotAcknowledgePresentation() {
        val record = record("id")
        val preview = projectTimelineRow(record.copy(pointer = TimelineBodyPointer("body", record.body.size + 1L)))
        assertEquals(TimelineRowReadiness.BodyRequired, preview.readiness)
        assertNull(preview.presentedRevision)
        val correction = projectTimelineRow(record.copy(deferredCorrections = 3))
        assertEquals(TimelineRowReadiness.CorrectionRequired, correction.readiness)
        assertNull(correction.item)
        assertNull(correction.presentedRevision)
        val opaque = projectTimelineRow(record.copy(contentType = "future/type"))
        assertEquals(TimelineRowReadiness.Opaque, opaque.readiness)
        assertNull(opaque.presentedRevision)
    }

    @Test fun a2uiEvidenceSurvivesProjectionReplayWithoutMutatingDurableBody() {
        val content = """Intro<a2ui-json>[{"version":"v0.9","createSurface":{"surfaceId":"s1","catalogId":"basic"}}]</a2ui-json>Outro"""
        val row = record("a2ui", content)
        val bytes = row.body.copyOf()
        repeat(3) {
            val projected = projectTimelineRow(row)
            assertEquals(1, projected.a2ui.size)
            val item = projected.item as com.letta.mobile.data.chat.projection.ChatRenderItem.Single
            assertEquals("IntroOutro", item.message.content)
            kotlin.test.assertContentEquals(bytes, row.body)
        }
        val invalid = record("invalid", "<a2ui-json>{not-json}</a2ui-json>")
        val item = projectTimelineRow(invalid).item as com.letta.mobile.data.chat.projection.ChatRenderItem.Single
        assertEquals("<a2ui-json>{not-json}</a2ui-json>", item.message.content)
    }

    private fun record(id: String, content: String = "hello"): TimelineSettledRecord {
        val event = AssistantMessage(id = id, contentRaw = JsonPrimitive(content),
            date = "2026-01-01T00:00:00Z").toTimelineEvent(0.0)!!
        val bytes = TimelineSnapshotCodec.json.encodeToString(StoredTimelineEvent.serializer(),
            event.toStoredTimelineEvent()).encodeToByteArray()
        return TimelineSettledRecord(TimelinePageKey(0, TimelineMessageId(id)),
            "application/vnd.letta.timeline-event+json;version=1", bytes, 1)
    }
}
