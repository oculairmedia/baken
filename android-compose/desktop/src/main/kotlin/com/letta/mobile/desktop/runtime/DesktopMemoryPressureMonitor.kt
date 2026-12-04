package com.letta.mobile.desktop.runtime

import com.letta.mobile.data.platform.HeapPressure
import com.letta.mobile.data.platform.HeapPressureGate
import com.letta.mobile.data.platform.HeapPressurePoller
import com.letta.mobile.data.platform.MemoryPressure
import com.letta.mobile.data.platform.MemoryPressureLevel
import com.letta.mobile.data.platform.collectionUsageOf
import com.letta.mobile.data.platform.isTenuredHeap
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import dev.nucleusframework.core.runtime.ExecutableRuntime
import java.lang.management.ManagementFactory
import java.lang.management.MemoryUsage
import javax.management.NotificationEmitter
import javax.management.NotificationListener
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Reports heap pressure from the tenured pool's usage measured right after a collection, which is
 * live data. Raw heap usage counts uncollected garbage and reads as nearly full before every GC.
 */
internal class DesktopMemoryPressureMonitor(
    val gate: HeapPressureGate = HeapPressureGate(floorWindow = Duration.ZERO, repeatAfter = 30.seconds),
    val emit: (MemoryPressureLevel) -> Unit = MemoryPressure::emit,
) {
    fun onCollectionUsage(usage: MemoryUsage) {
        gate.offer(usage.used, HeapPressure.effectiveMax(usage.max, usage.committed))?.let(emit)
    }
}

/**
 * Arms a collection-usage threshold at the MODERATE watermark on each tenured heap pool; the JVM
 * then notifies after every collection that leaves the pool above it. Closing disarms them. A GraalVM
 * native image takes no thresholds, so there the same gate is polled once per collection instead.
 */
internal fun installDesktopMemoryPressure(
    monitor: DesktopMemoryPressureMonitor = DesktopMemoryPressureMonitor(),
): AutoCloseable {
    if (ExecutableRuntime.isGraalVmNativeImage) {
        return HeapPressurePoller(monitor.gate, monitor.emit, onStart = ::reportPollerStart).start(5.seconds)
    }
    val pools = ManagementFactory.getMemoryPoolMXBeans().filter(::isTenuredHeap)
    pools.forEach { pool ->
        val max = HeapPressure.effectiveMax(pool.usage.max, pool.usage.committed)
        pool.collectionUsageThreshold = (max * HeapPressure.MODERATE_RATIO).toLong()
    }
    val emitter = ManagementFactory.getMemoryMXBean() as NotificationEmitter
    val listener = NotificationListener { notification, _ -> collectionUsageOf(notification)?.let(monitor::onCollectionUsage) }
    emitter.addNotificationListener(listener, null, null)
    return AutoCloseable {
        emitter.removeNotificationListener(listener)
        pools.forEach { it.collectionUsageThreshold = 0L }
    }
}

private fun reportPollerStart(available: Boolean, period: Duration) {
    Telemetry.event("HeapPressure", "poller.start", "available" attr available, "periodMs" attr period.inWholeMilliseconds)
}
