package com.letta.mobile.data.voice.alba.handsfree.machine

import com.letta.mobile.data.voice.alba.handsfree.AlbaHandsFreeSettings
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeState
import com.letta.mobile.data.voice.alba.handsfree.effect.CaptureOrigin
import com.letta.mobile.data.voice.alba.handsfree.effect.HandsFreeEffect
import com.letta.mobile.data.voice.alba.handsfree.effect.SelectWhy
import com.letta.mobile.data.voice.alba.wire.TriageRid

/** The answer to the turn claim of the current capture. */
internal enum class Claim {
    /** Not asked, or not needed. */
    NONE,

    /** Asked; no answer yet. */
    PENDING,

    /** This device owns the turn. */
    GRANTED,
}

/** A start the person asked for before the microphone was up. */
internal sealed interface PendingStart {
    /** "Tap to ask". */
    data class Tap(val takeover: Boolean) : PendingStart

    /** "Talk live". */
    data object Talk : PendingStart
}

/** The utterance being captured. */
internal data class CaptureState(
    val rid: TriageRid,
    val origin: CaptureOrigin,
    /** Audio in the capture so far, pre-roll included, in milliseconds. */
    val audioMs: Int,
    /** Time since the capture started, in milliseconds. */
    val elapsedMs: Int = 0,
    val speechMs: Int = 0,
    val silenceMs: Int = 0,
    /** At least 200 ms of speech after the wake point. */
    val heard: Boolean = false,
    /** Elapsed time of the last speculative partial. */
    val lastPartialAtMs: Int = 0,
    val pauseSent: Boolean = false,
    /** The capture ended and is waiting for the turn claim. */
    val finished: Boolean = false,
)

/** The auto-end tracking of a live call. All times are the call's own clock in milliseconds. */
internal data class LiveState(
    /** Milliseconds since the call went live, summed from microphone frames. */
    val clockMs: Long = 0,
    /** The user's speech now reaches the model. */
    val micOpen: Boolean = false,
    val lastActivityMs: Long = 0,
    val helpersPending: Int = 0,
    val userRunMs: Int = 0,
    val lastUserSpeechMs: Long = 0,
    /** An utterance is being cut from the user's speech. */
    val uttActive: Boolean = false,
    val uttSpeechMs: Int = 0,
    val uttSilenceMs: Int = 0,
    val uttAudioMs: Long = 0,
    val uttSeq: Long = 0,
    /** The utterance sent to the classifier whose answer is awaited: its sequence and end time. */
    val classifying: Pair<Long, Long>? = null,
    val candidate: CloseCandidate? = null,
    val closing: Closing? = null,
    /** What Alba said since the user last finished an utterance (the last 600 characters). */
    val albaSince: String = "",
    /** The tail of the call's captions (the last 300 characters), sent with each classified utterance. */
    val albaTail: String = "",
)

/** The classifier's verdict on the user's last utterance. */
internal data class CloseCandidate(val ending: Double, val question: Boolean, val uttEndMs: Long)

/** The "ending, tap to keep talking" grace window. */
internal data class Closing(val sinceMs: Long, val startedMs: Long, val uttEndMs: Long)

/** The whole hands-free machine's state. */
internal data class HandsFreeModel(
    val settings: AlbaHandsFreeSettings,
    val view: HandsFreeState = HandsFreeState(),
    val capture: CaptureState? = null,
    val claim: Claim = Claim.NONE,
    val selecting: SelectWhy? = null,
    val pending: PendingStart? = null,
    val takeoverNext: Boolean = false,
    /** Slow estimate of the room's loudness, for the endpointer. */
    val noiseFloor: Float = INITIAL_NOISE_FLOOR,
    val followElapsedMs: Int = 0,
    /** Alba's own audio is playing or just stopped, so the wake word must not be heard. */
    val wakeSuppressed: Boolean = false,
    val live: LiveState = LiveState(),
    val ridPrefix: String,
    val ridCount: Long = 0,
) {
    /** The loudness above which a frame counts as speech. */
    val speechThreshold: Float get() = maxOf(MIN_SPEECH_THRESHOLD, noiseFloor * NOISE_MULTIPLIER)

    /** Where the machine is. */
    val mode get() = view.mode

    /** This model with its public state changed by [change]. */
    fun withView(change: HandsFreeState.() -> HandsFreeState): HandsFreeModel = copy(view = view.change())

    /** Shared values. */
    companion object {
        /** The initial room loudness, 0.004 as in the prototype. */
        const val INITIAL_NOISE_FLOOR: Float = 0.004f

        /** The least speech threshold. */
        const val MIN_SPEECH_THRESHOLD: Float = 0.008f

        /** Speech is this many times louder than the noise floor. */
        const val NOISE_MULTIPLIER: Float = 3f

        /** A fresh model; [ridPrefix] makes triage request ids unique to this install and session. */
        fun initial(settings: AlbaHandsFreeSettings, ridPrefix: String): HandsFreeModel =
            HandsFreeModel(settings.validated(), ridPrefix = ridPrefix)
    }
}

/** A transition's result. */
internal data class HandsFreeStep(val model: HandsFreeModel, val effects: List<HandsFreeEffect> = emptyList()) {
    /** This step followed by [more] effects. */
    operator fun plus(more: List<HandsFreeEffect>): HandsFreeStep = copy(effects = effects + more)
}
