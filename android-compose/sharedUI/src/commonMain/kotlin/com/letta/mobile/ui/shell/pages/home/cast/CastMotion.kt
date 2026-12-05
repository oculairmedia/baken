package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * One mascot as the stage draws it: where its tile is ([x], [y], dp from the container's top-left)
 * and how far it has faded in ([shown], 0..1). These are read in the layout and draw phases only
 * (an offset lambda, a graphics layer), so a moving mascot relays out and redraws without
 * recomposing anything. Its motion (the spring on each axis, the fade, the hand) lives here too, so
 * a frame touches only fields that already exist.
 */
@Stable
internal class CastSlot(val id: String) {
    val x: MutableFloatState = mutableFloatStateOf(0f)
    val y: MutableFloatState = mutableFloatStateOf(0f)
    val shown: MutableFloatState = mutableFloatStateOf(0f)

    internal val across = CastAxis()
    internal val down = CastAxis()
    internal var fade = 0f
    internal var held = false

    /** Stands at [spot] at once, with no speed. */
    internal fun place(spot: Offset) {
        across.place(spot.x)
        down.place(spot.y)
    }

    /** Aims at [spot]; a held slot stays under the hand. */
    internal fun aim(spot: Offset) {
        if (held) return
        across.target = spot.x
        down.target = spot.y
    }

    /** One step of [seconds] on [spring]: true while it still moves or fades. */
    internal fun advance(seconds: Float, spring: CastSpring): Boolean {
        fade = spring.fade(fade, seconds)
        val jump = spring.snap || held
        if (!jump) {
            across.ease(seconds, spring.omega)
            down.ease(seconds, spring.omega)
        }
        val arrived = jump || (across.settled && down.settled)
        if (arrived) {
            across.land()
            down.land()
        }
        return !arrived || fade < 1f
    }

    /** Writes the drawn state only when it changed, so a still slot invalidates nothing. */
    internal fun publish() {
        if (x.floatValue != across.pos) x.floatValue = across.pos
        if (y.floatValue != down.pos) y.floatValue = down.pos
        if (shown.floatValue != fade) shown.floatValue = fade
    }
}

/** One axis of a slot on a critically damped spring: where it is, how fast it goes, where it heads. */
internal class CastAxis {
    var pos = 0f
    var vel = 0f
    var target = 0f

    /** Closer than this (dp, dp/s) is arrived. */
    val settled: Boolean get() = abs(target - pos) < REST && abs(vel) < REST

    fun place(at: Float) {
        pos = at
        target = at
        vel = 0f
    }

    fun land() {
        pos = target
        vel = 0f
    }

    /** The critically damped spring's exact solution over [seconds]: no overshoot, whatever the step. */
    fun ease(seconds: Float, omega: Float) {
        val d = pos - target
        val c = vel + omega * d
        val decay = exp(-omega * seconds)
        pos = target + (d + c * seconds) * decay
        vel = (vel - omega * c * seconds) * decay
    }

    private companion object {
        const val REST = 0.05f
    }
}

/** How the cast moves: the spring's natural frequency, the fade-in time, and whether to snap instead. */
internal class CastSpring(stiffness: Float, private val enterSeconds: Float) {
    val omega = sqrt(stiffness)
    var snap = false

    fun fade(from: Float, seconds: Float): Float =
        if (snap || enterSeconds <= 0f) 1f else (from + seconds / enterSeconds).coerceAtMost(1f)
}

/**
 * The cast's motion: each slot eases toward its spot on a critically damped spring (the closed form,
 * so it never overshoots or bounces, whatever the frame time), fades in where it first stands, and
 * follows a hand exactly while held. A frame ([step]) walks the slots by index and allocates nothing;
 * once every slot has arrived it stops asking for frames ([moving] goes false) until a new spot, a
 * hold or a release wakes it ([awaitMotion]).
 */
@Stable
internal class CastMotion(stiffness: Float, enterSeconds: Float) {
    /** The slots on stage, in placement order; replaced only when the cast's membership changes. */
    var slots: List<CastSlot> by mutableStateOf(emptyList())
        private set

    /** Steps taken since the motion was made: a settled cast takes none. */
    var steps: Long = 0L
        private set

    /** True while some slot has somewhere to go. */
    var moving: Boolean = false
        private set

    private val spring = CastSpring(stiffness, enterSeconds)

    /** Snap instead of ease (reduced motion). */
    var snap: Boolean
        get() = spring.snap
        set(value) {
            spring.snap = value
        }

    private var lastNanos = 0L
    private val wakes = Channel<Unit>(Channel.CONFLATED)

    /** One frame at [nanos]: the same callback every frame, so the loop allocates no lambda. */
    val onFrame: (Long) -> Unit = { nanos -> frame(nanos) }

    /**
     * The sim's spots for the cast, in placement order. A slot that was on stage keeps its place and
     * eases to its new spot; a new one appears at its spot and fades in; a missing one leaves.
     */
    fun retarget(spots: Map<String, Offset>) {
        if (spots.keys.toList() != slots.map { it.id }) {
            val kept = slots.associateBy { it.id }
            slots = spots.map { (id, spot) -> kept[id] ?: newSlot(id, spot) }
        }
        slots.forEach { slot -> slot.aim(spots.getValue(slot.id)) }
        wake()
    }

    /** The hand has [id]'s tile at [topLeft]: it stands exactly there until [release]. */
    fun hold(id: String, topLeft: Offset) {
        val slot = slotOf(id) ?: return
        slot.held = true
        slot.across.target = topLeft.x
        slot.down.target = topLeft.y
        wake()
    }

    /** The hand let go of [id]: it eases to the spot the sim gives it next. */
    fun release(id: String) {
        val slot = slotOf(id) ?: return
        slot.held = false
        slot.across.vel = 0f
        slot.down.vel = 0f
    }

    /** Where [id]'s tile is now, or null when it is not on stage. */
    fun positionOf(id: String): Offset? = slotOf(id)?.let { Offset(it.across.pos, it.down.pos) }

    /** Suspends until there is motion to play. */
    suspend fun awaitMotion() {
        while (!moving) wakes.receive()
        lastNanos = 0L
    }

    /** Advances every slot by [seconds]; true while any still moves. Exposed for tests. */
    fun step(seconds: Float): Boolean {
        steps++
        CastMotionWork.steps++
        val current = slots
        var anyMoving = false
        for (i in current.indices) {
            val slot = current[i]
            if (slot.advance(seconds, spring)) anyMoving = true
            slot.publish()
        }
        moving = anyMoving
        return anyMoving
    }

    private fun frame(nanos: Long) {
        val seconds = if (lastNanos == 0L) 0f else ((nanos - lastNanos) / NANOS_PER_SECOND).coerceAtMost(MAX_FRAME_SECONDS)
        lastNanos = nanos
        step(seconds)
    }

    private fun newSlot(id: String, spot: Offset): CastSlot =
        CastSlot(id).apply {
            place(spot)
            publish()
        }

    private fun slotOf(id: String): CastSlot? = slots.firstOrNull { it.id == id }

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
