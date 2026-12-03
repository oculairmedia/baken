package com.letta.mobile.data.platform

import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.util.Timer
import kotlin.concurrent.timer
import kotlin.time.Duration

/** The heap as the most recent collection left it: [usedBytes] survived it, out of [maxBytes]. */
data class CollectionSample(val collections: Long, val usedBytes: Long, val maxBytes: Long)

/**
 * Heap pressure for a runtime that cannot notify on collection-usage thresholds, such as a GraalVM
 * native image (its pools report usage after a collection but take no thresholds). Each [poll]
 * reads the heap pools' usage after the latest collection and offers it to [gate] only when the
 * collection count has moved, so like the notification path it reads live data once per collection.
 */
class HeapPressurePoller(
    private val gate: HeapPressureGate,
    private val emit: (MemoryPressureLevel) -> Unit,
    private val sample: () -> CollectionSample? = ::sampleCollectionUsage,
) {
    private var lastCollections = -1L

    fun poll() {
        val reading = sample() ?: return
        if (reading.collections == lastCollections) return
        lastCollections = reading.collections
        gate.offer(reading.usedBytes, reading.maxBytes)?.let(emit)
    }

    /**
     * Polls every [period] on a daemon timer until closed. When this runtime reports no usage after
     * a collection, nothing is armed and the returned handle does nothing: there is no live-heap
     * signal to read, and raw usage would report pressure before every collection.
     */
    fun start(period: Duration): AutoCloseable {
        val available = sample() != null
        Telemetry.event(TAG, "poller.start", "available" attr available, "periodMs" attr period.inWholeMilliseconds)
        if (!available) return AutoCloseable {}
        val poller: Timer = timer(name = "heap-pressure", daemon = true, period = period.inWholeMilliseconds) { poll() }
        return AutoCloseable { poller.cancel() }
    }

    private companion object {
        const val TAG = "HeapPressure"
    }
}

/** Every heap pool's usage after the last collection, or null when this runtime does not track it. */
fun sampleCollectionUsage(): CollectionSample? {
    val usages = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }.mapNotNull { it.collectionUsage }
    if (usages.isEmpty()) return null
    val collections = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }
    return CollectionSample(collections, usages.sumOf { it.used }, Runtime.getRuntime().maxMemory())
}
