package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TimelineBoundedStoreContractTest {
    private val store: TimelineBoundedStore = InMemoryTimelineStore()
    private val scope = TimelineScope("backend", "chat")

    @Test fun isolatesScopesAndCopiesArrays() = runTest {
        val bytes = byteArrayOf(1)
        store.transaction(scope) {
            putEvidence("key", bytes)
            nextRevision()
        }
        bytes[0] = 2
        store.read(scope) { evidence("key", 1)!![0] = 3 }
        store.read(scope) { assertContentEquals(byteArrayOf(1), evidence("key", 1)) }
        store.read(scope.copy(conversationId = "other")) { assertNull(evidence("key", 1)) }
    }

    @Test fun failureAndCancellationNeverPublish() = runTest {
        assertFailsWith<IllegalStateException> {
            store.transaction(scope) {
                nextRevision()
                error("abort")
            }
        }
        launch {
            store.transaction(scope) {
                putEvidence("key", byteArrayOf(1))
                nextRevision()
                cancel()
            }
        }.join()
        store.read(scope) {
            assertNull(evidence("key", 1))
            assertEquals(0L, checkpoint().revision)
        }
    }

    @Test fun snapshotsSurviveLaterRevisions() = runTest {
        store.read(scope) {
            val start = checkpoint()
            store.transaction(scope) { assertEquals(1L, nextRevision()) }
            assertEquals(start, checkpoint())
        }
        store.transaction(scope) { assertEquals(2L, nextRevision()) }
    }

    @Test fun fiveThousandRowsRemainAddressableWithBoundedReads() = runTest {
        val bytes = byteArrayOf(1, 2)
        store.transaction(scope) {
            repeat(5000) {
                val key = TimelinePageKey(it.toLong(), TimelineMessageId("row-$it"))
                put(TimelineStoredRecord(key, "opaque", bytes))
            }
            nextRevision()
        }
        bytes[0] = 3
        store.read(scope) {
            val page = metadata(TimelineReadPosition.Tail, 2)
            assertEquals(listOf(4998L, 4999L), page.rows.map { it.key.order })
            assertEquals(0L, locate(TimelineMessageId("row-0"))?.order)
            assertContentEquals(byteArrayOf(1), body(page.rows.first().body, 0, 1))
        }
    }
}
