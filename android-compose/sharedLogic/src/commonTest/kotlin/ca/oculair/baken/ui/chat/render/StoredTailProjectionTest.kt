package ca.oculair.baken.ui.chat.render

import ca.oculair.baken.data.chat.projection.ChatMessageListChange
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineEvent
import ca.oculair.baken.data.timeline.snapshot.TimelineSnapshotCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StoredTailProjectionTest {
    private val payload = """
        {"scope":{"backendId":"backend","conversationId":"conversation"},"revision":8,
         "events":[{"position":1,"otid":"server-first","serverId":"first","messageType":"ASSISTANT",
                    "content":"First","dateIso":"2026-04-19T06:00:00Z","runId":"run"},
                   {"position":2,"otid":"server-tail","serverId":"tail","messageType":"ASSISTANT",
                    "content":"Last","dateIso":"2026-04-19T06:00:01Z","runId":"run"}]}
    """.trimIndent()
    private val surface = """<a2ui-json>[{"version":"v0.9","deleteSurface":{"surfaceId":"one"}}]</a2ui-json>"""
    private val restored = TimelineSnapshotCodec.storedEnvelopeToTimeline(assertNotNull(TimelineSnapshotCodec.decode(payload)))
    private val projector = ChatTimelineProjector()
    private val first = restored.events.first() as TimelineEvent.Confirmed
    private val tail = restored.events.last() as TimelineEvent.Confirmed

    private fun ChatTimelineProjector.render(timeline: Timeline, streaming: Boolean = false) =
        project(timeline, olderPrefixFor(timeline.conversationId), ChatUiState(), streaming)

    @Test
    fun replacingAnExtractedTailKeepsOnlyTheEarlierSurfaceAndRestoresItsVisibleRow() {
        val prefix = restored.replaceByServerId(first.copy(content = "First\n$surface"))
        val initial = projector.render(prefix)
        assertEquals(1, initial.a2uiMessages.size)
        val hidden = projector.render(prefix.replaceByServerId(tail.copy(content = surface)))
        assertEquals(ChatMessageListChange.ReplaceTail, hidden.messageListChange)
        assertEquals(listOf("first"), hidden.ui.map { it.id })
        assertEquals(2, hidden.a2uiMessages.size)
        val visible = projector.render(prefix)
        assertEquals(ChatMessageListChange.ReplaceTail, visible.messageListChange)
        assertEquals(initial.a2uiMessages, visible.a2uiMessages)
        assertEquals(ChatTimelineProjector().render(prefix).ui, visible.ui)
        assertTrue(visible.anyConfirmed)
    }

    @Test
    fun appendedTailReusesThePrefixAndAnInvisibleTickStillSettlesActivity() {
        val start = Timeline(restored.conversationId).append(first)
        val initial = projector.render(start)
        val appended = start.append(tail)
        val active = projector.render(appended, streaming = true)
        assertEquals(ChatMessageListChange.AppendTail, active.messageListChange)
        assertSame(initial.ui.first(), active.ui.first())
        assertEquals(1, active.eventsProjected)
        assertTrue(active.anyRunActive)
        val settled = projector.render(appended.replaceByServerId(tail.copy(seqId = 9)))
        assertTrue(settled.noChange)
        assertFalse(settled.anyRunActive)
        assertSame(active.ui, settled.ui)
        assertEquals(0, settled.eventsProjected)
    }
}
