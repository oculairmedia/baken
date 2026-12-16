package com.letta.mobile.data.timeline

import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.chat.voicecall.VoiceCallFixtures
import com.letta.mobile.data.timeline.snapshot.StoredTimelineEvent
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import com.letta.mobile.data.timeline.snapshot.TimelineSnapshotCodec
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/** The settled (paged) timeline shows a filed voice call as its row and drops the agent's bare acknowledgement of it. */
class VoiceCallSettledPageTest {
    private val scope = TimelineScope("backend", "conversation")

    @Test
    fun aSettledPageShowsTheCallAndDropsItsAcknowledgement() = runTest {
        val store = InMemoryTimelineStore()
        seed(store, 1, "user_message", "Hi", otid = "prompt-1")
        seed(store, 2, "assistant_message", "Hello!")
        seed(store, 3, "user_message", VoiceCallFixtures.entry(), otid = "voice-call-${VoiceCallFixtures.CALL_ID}")
        seed(store, 4, "reasoning_message", "File it; answer Noted.")
        seed(store, 5, "assistant_message", "Noted.")

        val shown = page(store).flatMap { it.messagesInOrder() }

        assertEquals(listOf("id-1", "id-2", "id-3"), shown.map { it.id })
        assertNotNull(shown.last().voiceCall)
        assertEquals("", shown.last().content)
    }

    @Test
    fun aSubstantiveAnswerStaysOnTheSettledPage() = runTest {
        val store = InMemoryTimelineStore()
        seed(store, 1, "user_message", VoiceCallFixtures.entry(), otid = "voice-call-x")
        seed(store, 2, "assistant_message", "Noted, and I moved your dentist reminder to noon tomorrow as you asked.")

        val shown = page(store).flatMap { it.messagesInOrder() }

        assertEquals(listOf("id-1", "id-2"), shown.map { it.id })
    }

    private suspend fun page(store: InMemoryTimelineStore): List<ChatRenderItem> {
        val writer = TimelineExactCanonicalWriter(scope, 64 * 1024)
        val engine = CanonicalTimelineEngine(store, writer, TimelinePageBudget(16, 64 * 1024), enabled = true)
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val page = engine.preparePage(selection, TimelineReadPosition.Tail, 16, "agent", DefaultTimelineSettledProjectionAdapter)
        return page.records.mapNotNull { (it.preparedPresentation as? TimelineSettledPresentation.Render)?.item }
    }

    private fun seed(store: InMemoryTimelineStore, id: Int, type: String, content: String, otid: String = "") {
        val key = TimelinePageKey(id.toLong(), TimelineMessageId("id-$id"))
        val event = StoredTimelineEvent(id.toDouble(), otid, content, "id-$id", type, "2026-12-10T23:32:0${id}Z")
        store.rows[key] = TimelineStoredRecord(
            key, TIMELINE_EVENT_CONTENT_TYPE,
            TimelineSnapshotCodec.json.encodeToString(StoredTimelineEvent.serializer(), event).encodeToByteArray(),
        )
    }
}
