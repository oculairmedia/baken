package com.letta.mobile.data.timeline

import com.letta.mobile.data.model.AssistantMessage
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TimelineExactCanonicalWriterTest {
    @Test fun liveReductionCommitsOnceAndRejectsStaleFence() = runTest {
        val store = Store()
        val engine = CanonicalTimelineEngine(store, TimelineExactCanonicalWriter(scope, 100_000), enabled = true)
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val stale = engine.beginLive(selection)
        val fence = engine.beginLive(selection)
        assertFalse(engine.ingest(stale, TimelineStreamFrame.Message(message("old"))))
        assertTrue(engine.ingest(fence, TimelineStreamFrame.Message(message("hello"))))
        assertEquals(0L, engine.publication.value.durableRevision)
        assertTrue(engine.ingest(fence, TimelineStreamFrame.Done))
        assertEquals(1, store.rows.size)
        assertEquals(1L, engine.publication.value.durableRevision)
        assertFalse(engine.acknowledgeSettlement(fence, emptyMap()))
        assertTrue(engine.acknowledgeSettlement(fence, mapOf(TimelineMessageId("id") to 1L)))
        assertEquals(null, engine.live.value)
    }

    @Test fun offscreenTerminalReleaseAllowsRolloverWithoutPretendingPresentation() = runTest {
        val store = Store()
        val engine = CanonicalTimelineEngine(store, TimelineExactCanonicalWriter(scope, 100_000), enabled = true)
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val fence = engine.beginLive(selection)
        assertFalse(engine.releaseTerminalOverlay(fence))
        engine.ingest(fence, TimelineStreamFrame.Message(message("hello")))
        engine.ingest(fence, TimelineStreamFrame.Done)
        assertTrue(engine.releaseTerminalOverlay(fence))
        assertFalse(engine.acknowledgeSettlement(fence, mapOf(TimelineMessageId("id") to 1L)))
        assertEquals(1, store.rows.size)
        val next = engine.beginLive(selection)
        assertFalse(engine.ingest(fence, TimelineStreamFrame.Message(message("stale"))))
        assertTrue(engine.ingest(next, TimelineStreamFrame.Message(message("hello world"))))
        engine.release(selection)
        assertEquals(null, engine.live.value)
    }

    @Test fun exactWriterPreservesKeyOnDuplicateAndReopen() = runTest {
        val store = Store()
        val writer = TimelineExactCanonicalWriter(scope, 100_000)
        val record = TimelineRemoteRecord(TimelineMessageId("id"), message("hello"), 0)
        store.transaction(scope) { assertTrue(writer.merge(this, record)); nextRevision() }
        val key = store.rows.keys.single()
        store.transaction(scope) { assertFalse(TimelineExactCanonicalWriter(scope, 100_000).merge(this, record)) }
        assertEquals(key, store.rows.keys.single())
        assertEquals(2, store.evidence.size)
    }

    @Test fun concurrentCursorCompletionsOnlyCommitCurrentRequest() = runTest {
        val store = Store()
        val engine = CanonicalTimelineEngine(store, TimelineExactCanonicalWriter(scope, 100_000), enabled = true)
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val requests = (1..64).map { engine.beginPage(selection) }
        val results = requests.map { request -> async {
            engine.applyPage(request, TimelineRemotePageResult.Page(request.remote.requestId, selection.generation,
                emptyList(), null, false, 0))
        } }.awaitAll()
        assertEquals(1, results.count { it == TimelineEnginePageOutcome.Applied })
        assertEquals(63, results.count { it == TimelineEnginePageOutcome.Stale })
        assertEquals(1L, store.current.revision)
    }

    @Test fun historicalCorrectionReadsOneBodyAmong28kRows() = runTest {
        val store = Store()
        val writer = TimelineExactCanonicalWriter(scope, 100_000)
        store.transaction(scope) { writer.merge(this, TimelineRemoteRecord(TimelineMessageId("id"), message("hello"), 0)) }
        val seed = store.rows.values.single()
        repeat(28_000) { index ->
            val key = TimelinePageKey(index.toLong(), TimelineMessageId("history-$index"))
            store.rows[key] = seed.copy(key = key)
        }
        store.bodyReads = 0
        store.transaction(scope) { writer.merge(this, TimelineRemoteRecord(TimelineMessageId("id"), message("hello world"), 0)) }
        assertEquals(1, store.bodyReads)
        assertEquals(28_001, store.rows.size)
    }

    @Test fun aliasedSettlementAcknowledgesCanonicalIdentity() = runTest {
        val store = Store()
        val writer = TimelineExactCanonicalWriter(scope, 100_000)
        val canonical = message("hello").toTimelineEvent(0.0)!!.copy(serverId = "canonical")
        store.transaction(scope) { writer.mergeEvent(this, canonical); nextRevision() }
        val engine = CanonicalTimelineEngine(store, writer, enabled = true)
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val fence = engine.beginLive(selection)
        engine.publishLive(fence, TimelineLiveBlock(listOf(TimelineRemoteRecord(TimelineMessageId("id"), message("hello"), 0)), true))
        val revision = engine.publication.value.durableRevision
        assertFalse(engine.acknowledgeSettlement(fence, mapOf(TimelineMessageId("id") to revision)))
        assertTrue(engine.acknowledgeSettlement(fence, mapOf(TimelineMessageId("canonical") to revision)))
        assertEquals(1, store.rows.size)
    }

    @Test fun oversizedHistoricalMergeDefersDurablyWithoutBlockingCursor() = runTest {
        val store = Store()
        store.transaction(scope) { TimelineExactCanonicalWriter(scope, 100_000).merge(this,
            TimelineRemoteRecord(TimelineMessageId("id"), message("hello"), 0)); nextRevision() }
        val before = store.rows.values.single().body.copyOf()
        val engine = CanonicalTimelineEngine(store, TimelineExactCanonicalWriter(scope, 1), enabled = true)
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val request = engine.beginPage(selection)
        val page = TimelineRemotePageResult.Page(request.remote.requestId, selection.generation,
            listOf(TimelineRemoteRecord(TimelineMessageId("id"), message("hello world"), 0)), null, false, 0)
        assertEquals(TimelineEnginePageOutcome.Applied, engine.applyPage(request, page))
        kotlin.test.assertContentEquals(before, store.rows.values.single().body)
        assertFalse(store.current.hasMore)
        assertEquals(2L, store.current.revision)
        val identity = TimelineMessageId("id")
        assertEquals(mapOf(identity to 1L), engine.load(selection, TimelineReadPosition.Tail, 1).deferredCorrections)
        kotlin.test.assertFailsWith<TimelineMergeUnavailable> { engine.resolveCorrection(selection, identity, 1) }
        assertEquals(2L, store.current.revision)
        val reopened = CanonicalTimelineEngine(store, TimelineExactCanonicalWriter(scope, 100_000), enabled = true)
        val restored = assertIs<TimelineEngineOpen.Opened>(reopened.open(scope)).selection
        assertTrue(reopened.resolveCorrection(restored, identity, 100_000))
        assertFalse(reopened.resolveCorrection(restored, identity, 100_000))
        assertEquals(emptyMap(), reopened.load(restored, TimelineReadPosition.Tail, 1).deferredCorrections)
        assertTrue(store.rows.values.single().body.decodeToString().contains("hello world"))
        assertEquals(3L, store.current.revision)
    }

    @Test fun deferredSettlementRetainsOverlayUntilOrderedRepairsArePresented() = runTest {
        val store = Store()
        val identity = TimelineMessageId("id")
        store.transaction(scope) {
            TimelineExactCanonicalWriter(scope, 100_000).merge(this,
                TimelineRemoteRecord(identity, message("hello"), 0))
            nextRevision()
        }
        val engine = CanonicalTimelineEngine(store, TimelineExactCanonicalWriter(scope, 1), enabled = true)
        val selection = assertIs<TimelineEngineOpen.Opened>(engine.open(scope)).selection
        val fence = engine.beginLive(selection)
        assertTrue(engine.publishLive(fence, TimelineLiveBlock(
            listOf(TimelineRemoteRecord(identity, message("hello world"), 0)), true)))
        assertFalse(engine.acknowledgeSettlement(fence, mapOf(identity to 2L)))
        assertTrue(engine.resolveCorrection(selection, identity, 100_000))
        assertFalse(engine.acknowledgeSettlement(fence, mapOf(identity to 2L)))
        assertTrue(engine.acknowledgeSettlement(fence, mapOf(identity to 3L)))
    }

    @Test fun deferredQueuePreservesArrivalOrderAndReadsNoHistoricalBodiesDuringIngest() = runTest {
        val store = Store()
        val identity = TimelineMessageId("id")
        store.transaction(scope) {
            TimelineExactCanonicalWriter(scope, 100_000).merge(this,
                TimelineRemoteRecord(identity, message("hello"), 0))
        }
        val bounded = TimelineExactCanonicalWriter(scope, 1)
        repeat(64) { index ->
            store.transaction(scope) { bounded.merge(this,
                TimelineRemoteRecord(identity, message("hello" + "!".repeat(index + 1)), 0)) }
        }
        assertEquals(0, store.bodyReads)
        assertEquals(64L, store.read(scope) { deferredCorrectionCount(identity) })
        val repair = TimelineExactCanonicalWriter(scope, 100_000)
        repeat(64) { index ->
            store.transaction(scope) { assertTrue(repair.resolveNext(this, identity)) }
            assertEquals(63L - index, store.read(scope) { deferredCorrectionCount(identity) })
        }
        assertEquals(64, store.bodyReads)
        assertTrue(store.rows.values.single().body.decodeToString().contains("hello" + "!".repeat(64)))
        assertFalse(store.evidence.keys.any { it.startsWith("correction/id/") && it.substringAfterLast('/').toLongOrNull() != null })
    }

    private class Store : TimelineBoundedStore {
        var bodyReads = 0
        var current = TimelineDurableCheckpoint(0, TimelineContinuation.Initial, true)
        val rows = mutableMapOf<TimelinePageKey, TimelineStoredRecord>()
        val evidence = mutableMapOf<String, ByteArray>()
        override suspend fun <T> read(scope: TimelineScope, block: suspend TimelineStoreReader.() -> T): T = block(Tx())
        override suspend fun <T> transaction(scope: TimelineScope, block: suspend TimelineStoreTransaction.() -> T): T {
            val before = current
            val oldRows = rows.toMap()
            val oldEvidence = evidence.toMap()
            return try { block(Tx()) } catch (failure: Throwable) {
                current = before
                rows.clear(); rows.putAll(oldRows)
                evidence.clear(); evidence.putAll(oldEvidence)
                throw failure
            }
        }
        private inner class Tx : TimelineStoreTransaction {
            override suspend fun checkpoint() = current
            override suspend fun locate(identity: TimelineMessageId) = rows.keys.singleOrNull { it.identity == identity }
            override suspend fun metadata(position: TimelineReadPosition, maxRows: Int): TimelineMetadataPage {
                val selected = rows.values.sortedBy { it.key }.filter { position !is TimelineReadPosition.Around || it.key == position.key }.take(maxRows)
                return TimelineMetadataPage(selected.map { TimelineLedgerMetadata(it.key, TimelineBodyPointer(it.key.identity.value, it.body.size.toLong()), it.contentType, current.revision) }, null, null, current.revision)
            }
            override suspend fun body(pointer: TimelineBodyPointer, offset: Long, maxBytes: Int): ByteArray {
                bodyReads++
                val bytes = rows.values.single { it.key.identity.value == pointer.value }.body
                return bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + maxBytes))
            }
            override suspend fun evidence(key: String, maxBytes: Int): ByteArray? = evidence[key]?.also { check(it.size <= maxBytes) }?.copyOf()
            override suspend fun put(record: TimelineStoredRecord) { rows[record.key] = record.copy(body = record.body.copyOf()) }
            override suspend fun putEvidence(key: String, value: ByteArray) { evidence[key] = value.copyOf() }
            override suspend fun deleteEvidence(key: String) { evidence.remove(key) }
            override suspend fun cursor(continuation: TimelineContinuation?, hasMore: Boolean) { current = current.copy(continuation = continuation, hasMore = hasMore) }
            override suspend fun nextRevision(): Long { current = current.copy(revision = current.revision + 1); return current.revision }
            override suspend fun delete(identity: TimelineMessageId, reason: TimelineDurableDeleteReason) { rows.keys.removeAll { it.identity == identity } }
        }
    }

    companion object {
        private val scope = TimelineScope("backend", "conversation")
        private fun message(content: String) = AssistantMessage(id = "id", contentRaw = kotlinx.serialization.json.JsonPrimitive(content), date = "2026-01-01T00:00:00Z")
    }
}
