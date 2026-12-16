package com.letta.mobile.data.controller.reconnect

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The machine went to sleep or woke up (F04). */
sealed interface SuspendEvent {
    data object Suspended : SuspendEvent

    /** [sleptForMs] is the measured gap, or null when the platform did not say. */
    data class Resumed(val sleptForMs: Long?) : SuspendEvent
}

/**
 * A platform source of suspend/resume events. Consumers react to [SuspendEvent.Resumed] by
 * resetting backoff and crash counters and reconnecting at once, instead of waiting out a
 * backoff that was scheduled before the sleep.
 */
fun interface SystemSuspendSignal {
    fun events(): Flow<SuspendEvent>
}

/**
 * Portable suspend detector: a ticker that compares wall-clock time across a short delay.
 *
 * While the machine sleeps no coroutine runs, so the first tick after waking sees the wall clock
 * jump by about the length of the sleep. A gap larger than [tickInterval] + [threshold] reads as
 * a sleep and emits [SuspendEvent.Suspended] followed by [SuspendEvent.Resumed]. Both arrive
 * after the wake. The process supervisor can also inspect the last tick before an exit, since
 * the child may die before the first tick on resume.
 *
 * Used as the desktop fallback where no OS power notification is wired, and anywhere else a
 * platform hook is missing.
 */
class WallClockJumpSuspendSignal(
    private val clock: Clock = Clock.System,
    private val tickInterval: Duration = DEFAULT_TICK,
    private val threshold: Duration = DEFAULT_THRESHOLD,
) : SystemSuspendSignal {
    // Only the standard process clock feeds the desktop supervisor. Custom clocks stay independent.
    internal val wakeWindow = if (clock === Clock.System && tickInterval == DEFAULT_TICK && threshold == DEFAULT_THRESHOLD) {
        processWake
    } else {
        WakeWindow(tickInterval + threshold)
    }

    override fun events(): Flow<SuspendEvent> = flow {
        var last = clock.now()
        wakeWindow.start(last.toEpochMilliseconds())
        try {
            while (currentCoroutineContext().isActive) {
                delay(tickInterval)
                val now = clock.now()
                val gap = now - last
                last = now
                wakeWindow.tick(now.toEpochMilliseconds())
                if (gap > tickInterval + threshold) {
                    emit(SuspendEvent.Suspended)
                    emit(SuspendEvent.Resumed((gap - tickInterval).inWholeMilliseconds))
                }
            }
        } finally {
            wakeWindow.stop()
        }
    }

    companion object {
        val DEFAULT_TICK: Duration = 5.seconds
        val DEFAULT_THRESHOLD: Duration = 20.seconds
        internal val processWake = WakeWindow(DEFAULT_TICK + DEFAULT_THRESHOLD)
    }
}

/** Identifies a wake by the last tick before sleep, even when the exit watcher runs before the ticker. */
internal class WakeWindow(gap: Duration) {
    private val lock = SynchronizedObject()
    private val gapMs = gap.inWholeMilliseconds
    private var collectors = 0
    private var lastTick = 0L
    private var beforeSleep: Long? = null
    private var resumedAt = 0L

    fun start(now: Long) = synchronized(lock) {
        if (collectors == 0) lastTick = now
        collectors += 1
    }

    fun stop() {
        synchronized(lock) {
            collectors -= 1
            if (collectors == 0) beforeSleep = null
        }
    }

    fun tick(now: Long) = synchronized(lock) {
        if (now - lastTick > gapMs) {
            beforeSleep = lastTick
            resumedAt = now
        }
        lastTick = now
    }

    fun at(now: Long): Long? = synchronized(lock) {
        when {
            collectors == 0 -> null
            now - lastTick > gapMs -> lastTick
            now - resumedAt > WAKE_GRACE_MS -> null
            // The exit watcher may have sampled its clock just before the ticker acquired the lock.
            else -> beforeSleep?.takeIf { now - it > gapMs }
        }
    }

    private companion object {
        const val WAKE_GRACE_MS = 60_000L
    }
}
