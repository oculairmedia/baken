package com.letta.mobile.data.voice.alba.handsfree

import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseFocus

/** The hands-free engine's mode (`Mode` of the prototype's `engine.ts`). */
enum class HandsFreeMode {
    /** Not listening; the microphone is released. */
    OFF,

    /** Starting the microphone and the wake word. */
    ARMING,

    /** Listening for the wake phrase. */
    ARMED,

    /** Capturing one utterance. */
    CAPTURING,

    /** The utterance was uploaded; the server is deciding. */
    TRIAGING,

    /** A direct answer (a spoken lookup or a quick action) is running or playing. */
    DIRECT,

    /** Listening for a follow-up without the wake word. */
    FOLLOWUP,

    /** Opening the live call. */
    CONNECTING,

    /** In a live call. */
    LIVE,

    /** Waiting for Alba's last sound to die away before listening again. */
    ENDING,
}

/** A short explanation the screen may show for the last thing that happened. Text is the screen's. */
enum class HandsFreeNotice {
    /** Another device is active; this one stays quiet. */
    STANDBY,

    /** No device is active; the user must pick this one. */
    NO_ACTIVE_DEVICE,

    /** Another device took the conversation. */
    TAKEN_OVER,

    /** This device went quiet past the TTL and lost the lease. */
    LEASE_EXPIRED,

    /** The user did not say anything after the wake word. */
    NO_SPEECH,

    /** The request was not for the assistant and was ignored. */
    IGNORED,

    /** The device could not become the active one. */
    SELECT_FAILED,

    /** The microphone or wake word could not start. */
    ARM_FAILED,

    /** A direct answer failed. */
    DIRECT_FAILED,

    /** The call is about to end by itself; any speech or a tap keeps it going. */
    ENDING_SOON,
}

/** What the screen needs to draw hands-free mode. */
data class HandsFreeState(
    /** The mode. */
    val mode: HandsFreeMode = HandsFreeMode.OFF,
    /** Whether the wake word is armed between interactions. */
    val handsFree: Boolean = false,
    /** Who owns the lease, as last heard. */
    val focus: LeaseFocus = LeaseFocus.NONE,
    /** The lease epoch this device holds, or null. */
    val epoch: LeaseEpoch? = null,
    /** Seconds left before an idle call ends, shown only in the last five; null otherwise. */
    val idleLeftS: Int? = null,
    /** The call is in its "ending, tap to keep talking" grace window. */
    val closing: Boolean = false,
    /** The last notice, or null. */
    val notice: HandsFreeNotice? = null,
)
