package ca.oculair.baken.data.timeline

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TimelineOpenTrace
import ca.oculair.baken.util.attr
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

/** Emits only after unlocking. A cancelled waiter never acquired the snapshot lock. */
internal suspend inline fun <T> Mutex.withPageSnapshotTiming(action: () -> T): T {
    if (!TimelineOpenTrace.enabled()) return withLock(action = action)
    val queuedAt = TimeSource.Monotonic.markNow()
    var waitNanos: Long? = null
    var holdNanos = 0L
    try {
        return withLock {
            val acquiredAt = TimeSource.Monotonic.markNow()
            waitNanos = (acquiredAt - queuedAt).inWholeNanoseconds
            try {
                action()
            } finally {
                holdNanos = acquiredAt.elapsedNow().inWholeNanoseconds
            }
        }
    } finally {
        waitNanos?.let { wait ->
            Telemetry.event(
                "TimelineSnapshotTiming", "snapshot.lock",
                "wait_ns" attr wait, "hold_ns" attr holdNanos,
            )
        }
    }
}
