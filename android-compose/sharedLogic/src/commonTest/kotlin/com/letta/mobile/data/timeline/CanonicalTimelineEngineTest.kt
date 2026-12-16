package com.letta.mobile.data.timeline

import androidx.paging.PagingSource
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class CanonicalTimelineEngineTest {
    private val scope = TimelineScope("backend", "conversation")
    private val evidence = TimelineEvidencePort { _, _ -> TimelineEvidenceDecision.Unavailable("Exact evidence not installed") }

    @Test fun disabledByDefault() = runTest {
        assertTrue(CanonicalTimelineEngine(Store(), evidence).open(scope) is TimelineOpenResult.Unavailable)
    }

    @Test fun freshSourcesAndSelectionInvalidation() = runTest {
        val engine = CanonicalTimelineEngine(Store(), evidence, enabled = true)
        val selected = (engine.open(scope) as TimelineOpenResult.Opened).selection
        val first = selected.sourceFactory()
        assertNotSame(first, selected.sourceFactory())
        first.load(PagingSource.LoadParams.Refresh(null, 24, false))
        engine.open(scope.copy(conversationId = "other"))
        assertTrue(first.invalid)
        assertTrue(selected.sourceFactory().load(PagingSource.LoadParams.Refresh(null, 24, false)) is PagingSource.LoadResult.Invalid)
    }

    @Test fun cancellationEscapesPaging() = runTest {
        val store = Store()
        store.cancel = true
        val source = TimelineLedgerPagingSource(scope, store, TimelinePageBudget(64, 1024))
        assertFailsWith<CancellationException> { source.load(PagingSource.LoadParams.Refresh(null, 32, false)) }
        store.cancel = false
        assertTrue(source.load(PagingSource.LoadParams.Refresh(null, 32, false)) is PagingSource.LoadResult.Page)
        assertEquals(32, store.limit)
    }

    @Test fun thousandLiveReplacementsNeverVisitOrInvalidateSettledSource() = runTest {
        val store = Store()
        var projections = 0
        val reducer = TimelineLiveReducer { _, frame ->
            projections++
            val message = frame as com.letta.mobile.data.model.AssistantMessage
            TimelineLiveBlock(TimelineMessageId(message.id),
                com.letta.mobile.data.model.UiMessage(message.id, "assistant", message.content, ""), false,
                message.content.length.toLong())
        }
        val engine = CanonicalTimelineEngine(store, evidence, enabled = true, liveReducer = reducer)
        val selected = (engine.open(scope) as TimelineOpenResult.Opened).selection
        val source = selected.sourceFactory()
        source.load(PagingSource.LoadParams.Refresh(null, 24, false))
        val fence = engine.beginLive(selected)
        repeat(1000) { index ->
            engine.ingest(fence, com.letta.mobile.data.model.AssistantMessage("same", kotlinx.serialization.json.JsonPrimitive("x".repeat(index + 1))))
            assertTrue(!source.invalid)
            assertTrue(engine.selection.value === selected)
        }
        assertEquals(1000, projections)
        assertEquals(1000, engine.live.value?.block?.message?.content?.length)
        assertEquals(1, store.reads)
    }

    @Test fun signedOrderUsesIdentityTieBreakWithoutOverflow() {
        assertTrue(TimelinePageKey(Long.MIN_VALUE, TimelineMessageId("z")) < TimelinePageKey(Long.MAX_VALUE, TimelineMessageId("a")))
        assertTrue(TimelinePageKey(1, TimelineMessageId("a")) < TimelinePageKey(1, TimelineMessageId("b")))
    }

    private class Store : TimelineBoundedStore {
        var cancel = false
        var limit = 0
        var reads = 0
        override suspend fun readMetadata(scope: TimelineScope, position: TimelineReadPosition, maxRows: Int): TimelineMetadataPage {
            if (cancel) throw CancellationException("cancelled read")
            reads++
            limit = maxRows
            return TimelineMetadataPage(emptyList(), null, null, 0)
        }
        override suspend fun decode(scope: TimelineScope, rows: List<TimelineLedgerMetadata>, budget: TimelinePageBudget) =
            TimelineDecodedRows(emptyList(), 0, 0)
        override suspend fun locate(scope: TimelineScope, identity: TimelineMessageId): TimelinePageKey? = null
        override suspend fun <T> transaction(scope: TimelineScope, block: suspend TimelineStoreTransaction.() -> T): T =
            error("No fake persistence or canonical evidence")
    }
}
