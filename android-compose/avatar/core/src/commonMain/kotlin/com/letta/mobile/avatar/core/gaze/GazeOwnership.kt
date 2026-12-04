package com.letta.mobile.avatar.core.gaze

/**
 * Which source owns the look this tick. The names match the formal model in
 * `tools/mascot-gaze/MascotGaze.tla`, so the arbitration the property tests drive is the one TLC checks.
 *
 * Priority runs top to bottom: a scene look (a seat hand-off, a greeting look) beats a pointer that
 * demands a look, which beats a reaction's cued dwell, which beats the at-work content look, which
 * beats the resting plan.
 */
enum class GazeOwner {
    /** A seat hand-off or the greeting scene's lead ([GazeDirector.lead]). */
    SCENE,

    /** A pointer that moved near enough to demand a look, while the pointer is armed. */
    POINTER,

    /** A reaction's cued dwell or its follow-up ([GazeDirector.cue]). */
    REACTION,

    /** The at-work content look: the timeline's live edge, else the newest reply or the running tool. */
    WORK,

    /** The resting plan: asides, you, peers, the input. */
    REST,
}

/** What each source claims this tick; [GazeArbiter.owner] turns the claims into one owner. */
data class GazeClaims(
    val scene: Boolean = false,
    val pointer: Boolean = false,
    val reaction: Boolean = false,
    val work: Boolean = false,
)

/**
 * The pure arbitration between gaze sources. Ownership is a function of the claims alone, so an owner
 * can only change when a claim changes: an input (the pointer moved, a state, a cue, a scene look) or
 * a timer (a dwell, a lead or a pointer demand expiring, the pointer re-arming).
 */
object GazeArbiter {
    fun owner(claims: GazeClaims): GazeOwner = when {
        claims.scene -> GazeOwner.SCENE
        claims.pointer -> GazeOwner.POINTER
        claims.reaction -> GazeOwner.REACTION
        claims.work -> GazeOwner.WORK
        else -> GazeOwner.REST
    }

    /**
     * Hysteresis on the pointer's habituation. An armed pointer stays armed until its interest falls to
     * [floor]; a disarmed one re-arms only once the interest is back up to [rearm]. Without the band the
     * interest chatters across one threshold and the look ping-pongs between the pointer and the plan
     * for as long as the pointer keeps moving.
     */
    fun pointerArmed(wasArmed: Boolean, interest: Float, floor: Float, rearm: Float): Boolean =
        if (wasArmed) interest > floor else interest >= maxOf(rearm, floor)
}
