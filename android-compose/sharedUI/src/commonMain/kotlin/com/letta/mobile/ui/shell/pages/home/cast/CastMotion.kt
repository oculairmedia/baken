package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.channels.Channel

/**
 * The cast's motion: each slot eases toward its spot on a critically damped spring (the closed form,
 * so it never overshoots or bounces, whatever the frame time), fades in where it first stands, and
 * follows a hand exactly while held. A frame ([step]) walks the slots by index and allocates nothing;
 * once every slot has arrived it stops asking for frames ([moving] goes false) until a new spot, a
 * hold or a release wakes it ([awaitMotion]).
 */
@Stable
internal class CastMotion(private val frame: CastFrame) {
    /** The slots on stage, in placement order; replaced only when the cast's membership changes. */
    var slots: List<CastSlot> by mutableStateOf(emptyList())
        private set

    /** Steps taken since the motion was made: a settled cast takes none. */
    var steps: Long = 0L
        private set

    /** True while some slot has somewhere to go. */
    var moving: Boolean by mutableStateOf(false)
        private set

    /** Snap instead of ease (reduced motion). */
    var snap: Boolean
        get() = frame.snap
        set(value) {
            frame.snap = value
        }

    private var lastNanos = 0L
    private val wakes = Channel<Unit>(Channel.CONFLATED)

    /** One frame at its time in nanos: the same callback every frame, so the loop allocates no lambda. */
    val onFrame: (Long) -> Unit = { nanos ->
        val seconds = if (lastNanos == 0L) 0f else ((nanos - lastNanos) / NANOS_PER_SECOND).coerceAtMost(MAX_FRAME_SECONDS)
        lastNanos = nanos
        step(seconds)
    }

    /**
     * The sim's spots for the cast, in placement order. A slot that was on stage keeps its place and
     * eases to its new spot; a new one appears at its spot and fades in; a missing one leaves.
     */
    fun retarget(spots: Map<String, Offset>) {
        if (spots.keys.toList() != slots.map { it.id }) {
            val kept = slots.associateBy { it.id }
            slots = spots.map { (id, spot) -> kept[id] ?: CastSlot(id).apply { place(spot) } }
        }
        slots.forEach { slot -> slot.aim(spots.getValue(slot.id)) }
        wake()
    }

    /** Clamp existing slots immediately when the available field or tile size changes. */
    fun constrain(bodies: List<CastBody>, field: CastField) {
        val byId = bodies.associateBy { it.id }
        val fitting = slots.filter { slot ->
            val body = byId[slot.id] ?: return@filter false
            body.tile <= field.width && body.tile <= field.height
        }
        if (fitting.size != slots.size) slots = fitting
        slots.forEach { slot ->
            val body = byId.getValue(slot.id)
            val kept = CastRules.keepInside(body, slot.position, field)
            if (kept != slot.position) slot.place(kept)
        }
    }

    /** The hand has [slot]'s tile at [topLeft]: it stands exactly there until [release]. */
    fun hold(slot: CastSlot, topLeft: Offset) {
        slot.hold(topLeft)
        wake()
    }

    /** The hand let go of [slot]: it eases to the spot the sim gives it next. */
    fun release(slot: CastSlot) {
        slot.release()
        wake()
    }

    /** Suspends until there is motion to play. */
    suspend fun awaitMotion() {
        while (!moving) wakes.receive()
        lastNanos = 0L
    }

    /** Advances every slot by [seconds]; true while any still moves. Exposed for tests. */
    fun step(seconds: Float): Boolean {
        steps++
        CastMotionWork.steps++
        frame.seconds = seconds
        val current = slots
        var anyMoving = false
        for (i in current.indices) {
            val slot = current[i]
            if (slot.advance(frame)) anyMoving = true
            slot.publish()
        }
        moving = anyMoving
        return anyMoving
    }

    private fun wake() {
        moving = true
        wakes.trySend(Unit)
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000f

        /** A frame longer than this (the window was hidden) counts as this long. */
        const val MAX_FRAME_SECONDS = 0.1f
    }
}

/**
 * Every cast motion's steps, process-wide: a settled cast adds none, which is what the perf tests
 * check (one counter for every stage, so a test needs no handle on a particular one). Main thread only.
 */
internal object CastMotionWork {
    var steps: Long = 0L
}
