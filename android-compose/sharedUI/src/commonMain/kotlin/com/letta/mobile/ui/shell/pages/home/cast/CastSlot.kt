package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Offset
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

    private val across = CastAxis()
    private val down = CastAxis()
    private var fade = 0f

    /** True while a hand holds it: it stands exactly where the hand puts it. */
    var held = false
        private set

    /** Where its tile stands now. */
    val position: Offset get() = Offset(across.pos, down.pos)

    /** Stands at [spot] at once, with no speed, and shows it there. */
    fun place(spot: Offset) {
        across.place(spot.x)
        down.place(spot.y)
        publish()
    }

    /** Aims at [spot]; a held slot stays under the hand. */
    fun aim(spot: Offset) {
        if (!held) aimAt(spot)
    }

    /** The hand has it at [topLeft], without waiting for another frame. */
    fun hold(topLeft: Offset) {
        held = true
        place(topLeft)
    }

    /** The hand let go: it starts from rest toward its next spot. */
    fun release() {
        held = false
        across.stop()
        down.stop()
    }

    /** One step of [frame]: true while it still moves or fades. */
    fun advance(frame: CastFrame): Boolean {
        fade = frame.faded(fade)
        val jump = frame.snap || held
        if (!jump) {
            frame.ease(across)
            frame.ease(down)
        }
        val arrived = jump || (across.settled && down.settled)
        if (arrived) {
            across.land()
            down.land()
        }
        return !arrived || fade < 1f
    }

    /** Writes the drawn state only when it changed, so a still slot invalidates nothing. */
    fun publish() {
        if (x.floatValue != across.pos) x.floatValue = across.pos
        if (y.floatValue != down.pos) y.floatValue = down.pos
        if (shown.floatValue != fade) shown.floatValue = fade
    }

    private fun aimAt(spot: Offset) {
        across.aim(spot.x)
        down.aim(spot.y)
    }
}

/** One axis of a slot on a critically damped spring: where it is, how fast it goes, where it heads. */
internal class CastAxis {
    var pos = 0f
    var vel = 0f
    var target = 0f

    /** Arrived: closer than a hair (dp, dp/s). */
    val settled: Boolean get() = abs(target - pos) < REST && abs(vel) < REST

    fun place(at: Float) {
        pos = at
        target = at
        vel = 0f
    }

    fun aim(at: Float) {
        if (target != at) {
            target = at
            vel = 0f
        }
    }

    fun stop() {
        vel = 0f
    }

    fun land() {
        pos = target
        vel = 0f
    }

    private companion object {
        const val REST = 0.05f
    }
}

/**
 * One frame of the cast's motion: how long it lasts, the spring's natural frequency, the fade-in
 * time, and whether to snap instead (reduced motion). One per motion, reused every frame.
 */
internal class CastFrame(stiffness: Float, private val enterSeconds: Float) {
    private val omega = sqrt(stiffness)
    var seconds = 0f
    var snap = false

    /** The fade after this frame, from [from]. */
    fun faded(from: Float): Float =
        if (snap || enterSeconds <= 0f) 1f else (from + seconds / enterSeconds).coerceAtMost(1f)

    /** The critically damped spring's exact solution over this frame: no overshoot, whatever its length. */
    fun ease(axis: CastAxis) {
        val d = axis.pos - axis.target
        val c = axis.vel + omega * d
        val decay = exp(-omega * seconds)
        axis.pos = axis.target + (d + c * seconds) * decay
        axis.vel = (axis.vel - omega * c * seconds) * decay
    }
}
