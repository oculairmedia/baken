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

/**
 * One mascot as the stage draws it: where its tile is ([x], [y], dp from the container's top-left)
 * and how far it has faded in ([shown], 0..1). These are read in the layout and draw phases only
 * (an offset lambda, a graphics layer), so a moving mascot relays out and redraws without
 * recomposing anything.
 */
@Stable
internal class CastSlot(val id: String) {
    val x: MutableFloatState = mutableFloatStateOf(0f)
    val y: MutableFloatState = mutableFloatStateOf(0f)
    val shown: MutableFloatState = mutableFloatStateOf(0f)
}

/**
 * The cast's motion: each slot eases toward its spot on a critically damped spring (the closed form,
 * so it never overshoots or bounces, whatever the frame time), fades in where it first stands, and
 * follows a hand exactly while held. All per-body state is primitive arrays sized when the cast
 * changes, so a frame ([step]) allocates nothing; once every slot has arrived it stops asking for
 * frames ([moving] goes false) until a new spot, a hold or a release wakes it ([awaitMotion]).
 */
@Stable
internal class CastMotion(private val stiffness: Float, private val enterSeconds: Float) {
    /** The slots on stage, in placement order; replaced only when the cast's membership changes. */
    var slots: List<CastSlot> by mutableStateOf(emptyList())
        private set

    /** Steps taken since the motion was made: a settled cast takes none. */
    var steps: Long = 0L
        private set

    /** True while some slot has somewhere to go. */
    var moving: Boolean = false
        private set

    /** Snap instead of ease (reduced motion). */
    var snap: Boolean = false

    private var x = FloatArray(0)
    private var y = FloatArray(0)
    private var vx = FloatArray(0)
    private var vy = FloatArray(0)
    private var tx = FloatArray(0)
    private var ty = FloatArray(0)
    private var shown = FloatArray(0)
    private var held = BooleanArray(0)
    private var lastNanos = 0L
    private val omega = kotlin.math.sqrt(stiffness)
    private val wakes = Channel<Unit>(Channel.CONFLATED)

    /** One frame at [nanos]: the same callback every frame, so the loop allocates no lambda. */
    val onFrame: (Long) -> Unit = { nanos -> frame(nanos) }

    /**
     * The sim's spots for the cast, in placement order. A slot that was on stage keeps its place and
     * eases to its new spot; a new one appears at its spot and fades in; a missing one leaves.
     */
    fun retarget(spots: Map<String, Offset>) {
        if (spots.keys.toList() != slots.map { it.id }) rebuild(spots)
        slots.forEachIndexed { i, slot ->
            val spot = spots.getValue(slot.id)
            if (held[i]) return@forEachIndexed
            tx[i] = spot.x
            ty[i] = spot.y
        }
        wake()
    }

    /** The hand has [id]'s tile at [topLeft]: it stands exactly there until [release]. */
    fun hold(id: String, topLeft: Offset) {
        val i = indexOf(id) ?: return
        held[i] = true
        tx[i] = topLeft.x
        ty[i] = topLeft.y
        wake()
    }

    /** The hand let go of [id]: it eases to the spot the sim gives it next. */
    fun release(id: String) {
        val i = indexOf(id) ?: return
        held[i] = false
        vx[i] = 0f
        vy[i] = 0f
    }

    /** Where [id]'s tile is now, or null when it is not on stage. */
    fun positionOf(id: String): Offset? = indexOf(id)?.let { Offset(x[it], y[it]) }

    /** Suspends until there is motion to play. */
    suspend fun awaitMotion() {
        while (!moving) wakes.receive()
        lastNanos = 0L
    }

    /** Advances every slot by [seconds]; true while any still moves. Exposed for tests. */
    fun step(seconds: Float): Boolean {
        steps++
        CastMotionWork.steps++
        var anyMoving = false
        for (i in x.indices) {
            if (advance(i, seconds)) anyMoving = true
            publish(i)
        }
        moving = anyMoving
        return anyMoving
    }

    private fun frame(nanos: Long) {
        val seconds = if (lastNanos == 0L) 0f else ((nanos - lastNanos) / NANOS_PER_SECOND).coerceAtMost(MAX_FRAME_SECONDS)
        lastNanos = nanos
        step(seconds)
    }

    /** One slot one step: true while it still moves. */
    private fun advance(i: Int, seconds: Float): Boolean {
        shown[i] = if (snap || enterSeconds <= 0f) 1f else (shown[i] + seconds / enterSeconds).coerceAtMost(1f)
        val jump = snap || held[i]
        if (!jump) {
            easeAxis(i, seconds, horizontal = true)
            easeAxis(i, seconds, horizontal = false)
        }
        val arrived = jump || isSettled(i)
        if (arrived) land(i)
        return !arrived || shown[i] < 1f
    }

    private fun isSettled(i: Int): Boolean = isAt(i) && isStill(i)

    private fun isAt(i: Int): Boolean = abs(tx[i] - x[i]) < REST && abs(ty[i] - y[i]) < REST

    private fun isStill(i: Int): Boolean = abs(vx[i]) < REST && abs(vy[i]) < REST

    private fun land(i: Int) {
        x[i] = tx[i]
        y[i] = ty[i]
        vx[i] = 0f
        vy[i] = 0f
    }

    /** The critically damped spring's exact solution over [seconds] on one axis. */
    private fun easeAxis(i: Int, seconds: Float, horizontal: Boolean) {
        val pos = if (horizontal) x else y
        val vel = if (horizontal) vx else vy
        val target = if (horizontal) tx[i] else ty[i]
        val d = pos[i] - target
        val c = vel[i] + omega * d
        val decay = exp(-omega * seconds)
        pos[i] = target + (d + c * seconds) * decay
        vel[i] = (vel[i] - omega * c * seconds) * decay
    }

    /** Writes a slot's state only when it changed, so a still slot invalidates nothing. */
    private fun publish(i: Int) {
        val slot = slots[i]
        if (slot.x.floatValue != x[i]) slot.x.floatValue = x[i]
        if (slot.y.floatValue != y[i]) slot.y.floatValue = y[i]
        if (slot.shown.floatValue != shown[i]) slot.shown.floatValue = shown[i]
    }

    /** New arrays for the cast in [spots]; a slot that stays keeps its place, speed, fade and hold. */
    private fun rebuild(spots: Map<String, Offset>) {
        val old = Arrays(slots.withIndex().associate { (i, slot) -> slot.id to i }, x, y, vx, vy, shown, held)
        val kept = slots.associateBy { it.id }
        val size = spots.size
        x = FloatArray(size)
        y = FloatArray(size)
        vx = FloatArray(size)
        vy = FloatArray(size)
        tx = FloatArray(size)
        ty = FloatArray(size)
        shown = FloatArray(size)
        held = BooleanArray(size)
        slots = spots.entries.mapIndexed { i, (id, spot) ->
            val was = old.index[id]
            if (was == null) place(i, spot) else old.copyInto(this, was, i)
            kept[id] ?: CastSlot(id).also {
                it.x.floatValue = x[i]
                it.y.floatValue = y[i]
            }
        }
    }

    private fun place(i: Int, spot: Offset) {
        x[i] = spot.x
        y[i] = spot.y
    }

    /** The arrays before a rebuild, to carry a staying slot's state across. */
    private class Arrays(
        val index: Map<String, Int>,
        val x: FloatArray,
        val y: FloatArray,
        val vx: FloatArray,
        val vy: FloatArray,
        val shown: FloatArray,
        val held: BooleanArray,
    ) {
        fun copyInto(motion: CastMotion, from: Int, to: Int) {
            motion.x[to] = x[from]
            motion.y[to] = y[from]
            motion.vx[to] = vx[from]
            motion.vy[to] = vy[from]
            motion.shown[to] = shown[from]
            motion.held[to] = held[from]
        }
    }

    private fun indexOf(id: String): Int? = slots.indexOfFirst { it.id == id }.takeIf { it >= 0 }

    private fun wake() {
        moving = true
        wakes.trySend(Unit)
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000f

        /** A frame longer than this (the window was hidden) counts as this long. */
        const val MAX_FRAME_SECONDS = 0.1f

        /** Closer than this (dp, dp/s) is arrived. */
        const val REST = 0.05f
    }
}

/**
 * Every cast motion's steps, process-wide: a settled cast adds none, which is what the perf tests
 * check (one counter for every stage, so a test needs no handle on a particular one). Main thread only.
 */
internal object CastMotionWork {
    var steps: Long = 0L
}
