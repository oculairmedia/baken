package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.timeline.snapshot.TimelineImageBodyReader
import ca.oculair.baken.data.timeline.snapshot.TimelineImageBodyWriter
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.TimeSource

class MemoryWriteCostTest {
    private val scope = TimelineScope("backend", "chat")

    @Test fun imagePressureKeepsMessagesAndLeavesMissingReferencesAsPlaceholders() = runTest {
        val store = InMemoryTimelineStore(imageBudget = 4)
        val refs = store.transaction(scope) {
            val images = this as TimelineImageBodyWriter
            put(row(1))
            nextRevision()
            listOf(images.persistImage("YWJj"), images.persistImage("ZGVm"))
        }
        store.read(scope) {
            assertEquals(1, metadata(TimelineReadPosition.Tail, 1).rows.size)
            val images = this as TimelineImageBodyReader
            assertNull(images.resolveImage(refs.first()))
            assertEquals("ZGVm", images.resolveImage(refs.last()))
        }
    }

    @Test fun measureSingleWrites() = runTest {
        for (size in listOf(300, 5000)) {
            val store = InMemoryTimelineStore()
            store.transaction(scope) {
                repeat(size) { put(row(it)) }
                nextRevision()
            }
            val samples = LongArray(2000) { index ->
                val record = row(index % size)
                val start = TimeSource.Monotonic.markNow()
                store.transaction(scope) {
                    put(record)
                    nextRevision()
                }
                start.elapsedNow().inWholeNanoseconds
            }
            samples.sort()
            println("memory-write rows=$size medianNs=${samples[1000]} worstNs=${samples.last()}")
            assertEquals(2001L, store.read(scope) { checkpoint().revision })
        }
    }

    private fun row(index: Int) = TimelineStoredRecord(
        TimelinePageKey(index.toLong(), TimelineMessageId("row-$index")), "opaque", ByteArray(256),
    )
}
