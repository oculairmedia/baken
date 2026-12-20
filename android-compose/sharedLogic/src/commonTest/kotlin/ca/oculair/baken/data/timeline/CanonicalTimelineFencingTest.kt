package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CanonicalTimelineFencingTest {
    private val scope = TimelineScope("backend", "conversation")
    private val store = InMemoryTimelineStore()
    private val engine = CanonicalTimelineEngine(store, TimelineExactCanonicalWriter(scope, 100_000), enabled = true)
    private val key = TimelinePageKey(1, TimelineMessageId("fragment"))
    private val body = """
        {"position":1,"otid":"server-fragment","serverId":"fragment","messageType":"ASSISTANT",
         "content":"Hi","dateIso":"2026-04-19T06:00:00Z","runId":"run"}
    """.trimIndent().encodeToByteArray()

    @Test
    fun suppressionChangesPresentationOnceAndRetainsTheStoredPayload() = runTest {
        store.rows[key] = TimelineStoredRecord(key, TIMELINE_EVENT_CONTENT_TYPE, body.copyOf())
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        assertIs<TimelineSettledPresentation.Render>(presentation(selection))
        assertEquals(1, engine.suppressAbandonedTail(selection, "run", null, "cancelled", emptySet()))
        assertEquals(1L, engine.publication.value.durableRevision)
        assertIs<TimelineSettledPresentation.Drop>(presentation(selection))
        assertEquals(0, engine.suppressAbandonedTail(selection, "run", null, "cancelled", emptySet()))
        assertEquals(1L, engine.publication.value.durableRevision)
        assertContentEquals(body, store.rows.getValue(key).body)
    }

    @Test
    fun crossedNoProgressResponsesCannotRetireEitherRequest() = runTest {
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val history = engine.beginPage(selection)
        val recent = engine.beginReconcile(selection)
        assertEquals(TimelineEnginePageOutcome.Stale, engine.rejectNoProgress(history, recent.noProgress()))
        assertEquals(TimelineEnginePageOutcome.Stale, engine.rejectReconcileNoProgress(recent, history.noProgress()))
        assertEquals(TimelineEnginePageOutcome.NoProgress, engine.rejectNoProgress(history, history.noProgress()))
        assertEquals(TimelineEnginePageOutcome.NoProgress, engine.rejectReconcileNoProgress(recent, recent.noProgress()))
        assertEquals(TimelineEnginePageOutcome.Stale, engine.rejectNoProgress(history, history.noProgress()))
        assertEquals(TimelineEnginePageOutcome.Stale, engine.rejectReconcileNoProgress(recent, recent.noProgress()))
        assertEquals(0L, engine.publication.value.durableRevision)
    }

    private suspend fun presentation(selection: TimelineEngineSelection) =
        engine.preparePage(selection, TimelineReadPosition.Tail, 8, null).records.single().preparedPresentation

    private fun TimelineEngineRequest.noProgress() =
        TimelineRemotePageResult.NoProgress(remote.requestId, selection.generation, remote.continuation)
}
