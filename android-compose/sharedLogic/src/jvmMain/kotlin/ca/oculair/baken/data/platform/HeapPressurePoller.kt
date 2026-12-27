package ca.oculair.baken.data.platform

import java.lang.management.ManagementFactory
import java.lang.management.MemoryNotificationInfo
import java.lang.management.MemoryPoolMXBean
import java.lang.management.MemoryType
import java.lang.management.MemoryUsage
import java.util.Timer
import javax.management.Notification
import javax.management.openmbean.CompositeData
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
    /** Hears whether [start] armed the poller: the host's telemetry, which this package does not import. */
    private val onStart: (available: Boolean, period: Duration) -> Unit = { _, _ -> },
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
        onStart(available, period)
        if (!available) return AutoCloseable {}
        val poller: Timer = timer(name = "heap-pressure", daemon = true, period = period.inWholeMilliseconds) { poll() }
        return AutoCloseable { poller.cancel() }
    }
}

/** Every heap pool's usage after the last collection, or null when this runtime does not track it. */
internal fun sampleCollectionUsage(): CollectionSample? {
    val usages = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }.mapNotNull { it.collectionUsage }
    if (usages.isEmpty()) return null
    val collections = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }
    return CollectionSample(collections, usages.sumOf { it.used }, Runtime.getRuntime().maxMemory())
}

/** Old-generation pools: heap pools that take both a usage and a collection-usage threshold. */
fun isTenuredHeap(pool: MemoryPoolMXBean): Boolean =
    pool.type == MemoryType.HEAP && pool.isUsageThresholdSupported && pool.isCollectionUsageThresholdSupported

/** The pool usage a collection-usage threshold notification carries, or null for any other notification. */
fun collectionUsageOf(notification: Notification): MemoryUsage? {
    if (notification.type != MemoryNotificationInfo.MEMORY_COLLECTION_THRESHOLD_EXCEEDED) return null
    val data = notification.userData as? CompositeData ?: return null
    return MemoryNotificationInfo.from(data).usage
}
