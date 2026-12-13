package com.letta.mobile.ui.mascot.motion

import com.letta.mobile.avatar.core.model.AvatarReaction
import kotlin.math.PI
import kotlin.math.sin
import kotlin.time.Duration

/** A curious head cock on a poke, a little skipping bow on success. No idle clock. */
internal class MascotFlourish {
    var tilt = 0f
        private set
    var lift = 0f
        private set
    var active = false
        private set
    private var age = Duration.ZERO
    private var success = false
    private var side = -1f

    fun cue(reaction: AvatarReaction) {
        when (reaction) {
            AvatarReaction.RUN_FAILED, AvatarReaction.APPROVAL_ASK, AvatarReaction.SENT -> reset()
            AvatarReaction.POKE, AvatarReaction.RUN_DONE -> if (!active) {
                success = reaction == AvatarReaction.RUN_DONE
                side = -side
                active = true
                age = Duration.ZERO
            }
            else -> Unit
        }
    }

    fun advance(delta: Duration) {
        if (!active) return
        age += delta
        val phase = age.inWholeMilliseconds / (if (success) 560.0 else 420.0)
        if (phase >= 1.0) return reset()
        val envelope = sin(PI * phase).toFloat()
        val arc = envelope * envelope
        tilt = side * arc * if (success) 5f * sin(2 * PI * phase).toFloat() else 6f
        lift = if (success) 0.085f * arc else 0f
    }

    fun reset() {
        active = false
        tilt = 0f
        lift = 0f
    }
}
