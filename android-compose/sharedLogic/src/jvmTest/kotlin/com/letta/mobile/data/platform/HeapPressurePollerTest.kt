package com.letta.mobile.data.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class HeapPressurePollerTest {
    private val emitted = mutableListOf<MemoryPressureLevel>()
    private var next: CollectionSample? = null
    private val poller = HeapPressurePoller(
        gate = HeapPressureGate(floorWindow = Duration.ZERO, repeatAfter = 30.seconds),
        emit = emitted::add,
        sample = { next },
    )

    @Test
    fun aCollectionThatLeavesTheHeapAboveTheWatermarkIsReported() {
        next = CollectionSample(collections = 1, usedBytes = 80, maxBytes = 100)
        poller.poll()

        assertEquals(listOf(MemoryPressureLevel.MODERATE), emitted)
    }

    @Test
    fun theSameCollectionIsOfferedOnlyOnce() {
        next = CollectionSample(collections = 1, usedBytes = 95, maxBytes = 100)
        poller.poll()
        next = CollectionSample(collections = 1, usedBytes = 95, maxBytes = 100)
        poller.poll()

        assertEquals(listOf(MemoryPressureLevel.CRITICAL), emitted)
    }

    @Test
    fun aRuntimeWithoutCollectionUsageArmsNothing() {
        next = null
        poller.start(1.seconds).close()
        poller.poll()

        assertEquals(emptyList(), emitted)
    }

    @Test
    fun thisJvmReportsUsageAfterCollections() {
        val sample = sampleCollectionUsage()

        assertEquals(true, sample != null && sample.maxBytes > 0L)
    }
}
