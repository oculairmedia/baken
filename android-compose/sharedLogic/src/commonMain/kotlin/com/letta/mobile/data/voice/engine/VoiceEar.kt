package com.letta.mobile.data.voice.engine

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.CapturedAudioHandle
import com.letta.mobile.data.voice.VoiceError
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import kotlinx.coroutines.flow.Flow

/**
 * Hearing: the engine that turns the person's speech into turns.
 *
 * The ear OWNS its audio source (a microphone capture, a realtime model's input stream). Collecting
 * [listen] opens it; cancelling the collection closes it, and the collection must not return until
 * the source is released, so a second [listen] can never race a capture that is still running. The
 * loop bounds that wait and reports [com.letta.mobile.data.voice.VoiceErrorCode.UNRESPONSIVE] past it.
 *
 * The flow keeps listening across turns until cancelled: an engine that recognises one utterance at
 * a time restarts itself internally. Completing normally while collected is treated as a failure.
 *
 * End of turn is the ear's decision ([VoiceEarEvent.EndOfTurn]): a speech-to-text ear may use its
 * recogniser's endpointing, a realtime model its semantic turn detection. The loop has no silence
 * timer.
 */
interface VoiceEar {
    /** Opens the audio source and reports what is heard until the collection is cancelled. */
    fun listen(): Flow<VoiceEarEvent>

    /**
     * The person signalled they finished (a push-to-talk release or an explicit "send"). The ear
     * should finish the current turn now and emit [VoiceEarEvent.EndOfTurn] (or nothing when no
     * speech was heard).
     */
    fun commitTurn()

    /**
     * Echo-suppression hook: true while the app's own speech is queued or playing, false once the
     * mouth has confirmed it stopped (so the speaker is silent). An engine can apply echo
     * cancellation, raise its speech threshold so it does not hear the app (self-barge-in), or
     * ignore the microphone altogether (half-duplex). The loop only reports the fact; it does not
     * filter audio.
     */
    fun setOutputActive(active: Boolean) = Unit

    /**
     * Re-transcribes the retained capture [handle] (offered by [VoiceEarEvent.Failed.retry]) and
     * reports the result through the running [listen] flow. The ear keeps one capture for one
     * retry until its next capture starts. Returns false when the capture is no longer held.
     */
    fun retry(handle: CapturedAudioHandle): Boolean = false

    /**
     * Wake handoff: the microphone just moved from the wake-word listener to this ear, and [preRoll]
     * is the audio the listener heard between the wake phrase and the ear opening, so the words
     * said right after the phrase are not clipped. Called while the ear is closed, before its next
     * [listen]; the ear puts the audio ahead of what its microphone delivers, for that listen only.
     * Returns false when the ear cannot take audio (a recogniser that owns its own capture): those
     * words are then lost to it, and nothing else changes.
     */
    fun seed(preRoll: EarSeed): Boolean = false

    /**
     * The loop decided to listen on for a bounded follow-up after the answer ([FollowUp.WINDOW]):
     * the window is the ear's own, and ends with [VoiceEarEvent.FollowUpClosed] when nothing is said
     * in it (an ear whose recogniser gives up on silence by itself closes it then). Returns false
     * when the ear cannot bound a window; the loop then treats the window as closed at once. The
     * loop has no timer for it.
     */
    fun openFollowUpWindow(): Boolean = false
}

/**
 * Audio captured before an ear opened, to be heard first ([VoiceEar.seed]). Its [toString] reports
 * the size only.
 */
class EarSeed(
    /** The mono samples, oldest first; never log or keep them beyond the listen they seed. */
    val samples: ShortArray,
    /** Rate and channels of [samples]; an ear whose own format differs refuses the seed. */
    val format: AudioFrameFormat,
    /** The wake phrase that was heard, when the handoff came from one. */
    val phrase: WakePhrase? = null,
) {
    override fun toString(): String = "EarSeed(samples=${samples.size}, format=$format)"
}

/** What an ear reports while it listens. */
sealed interface VoiceEarEvent {
    /** The audio source is open. */
    data object ListeningStarted : VoiceEarEvent

    /** The input [level], for a meter. */
    data class InputLevel(
        /** The current loudness. */
        val level: AudioLevel,
    ) : VoiceEarEvent

    /** A provisional transcript of the turn so far. */
    data class PartialTranscript(
        /** The words so far. */
        val text: VoiceText,
    ) : VoiceEarEvent

    /** The person started speaking. While the app is speaking this is a barge-in. */
    data object SpeechStarted : VoiceEarEvent

    /**
     * The person stopped speaking: the turn is closed and its [EndOfTurn] follows once it has been
     * transcribed (possibly as an empty utterance). An ear that decides end of turn and transcript
     * together may skip it.
     */
    data object SpeechEnded : VoiceEarEvent

    /**
     * The ear offers the turn's words before it has decided the turn is over: after a short pause,
     * or from live partial words that already cover the whole turn. The loop may start answering
     * them, but plays nothing of that answer until the turn's [EndOfTurn] arrives with the same
     * words; [TentativeWithdrawn], or an [EndOfTurn] with other words, voids the offer and the
     * answer is dropped. An ear sends at most one offer per turn at a time.
     */
    data class TentativeEndOfTurn(
        /** The words offered. */
        val utterance: VoiceUtterance,
    ) : VoiceEarEvent

    /** The person went on speaking after a [TentativeEndOfTurn]: that offer is void and the turn goes on. */
    data object TentativeWithdrawn : VoiceEarEvent

    /** The ear decided the person finished a turn. */
    data class EndOfTurn(
        /** The turn, with whatever the ear decided about it. */
        val utterance: VoiceUtterance,
    ) : VoiceEarEvent

    /**
     * The bounded follow-up window ([VoiceEar.openFollowUpWindow]) closed with nothing said. Only
     * reported for a window the loop opened.
     */
    data object FollowUpClosed : VoiceEarEvent

    /** The ear failed; [retry] names a retained capture that can be retried once. */
    data class Failed(
        /** What failed. */
        val error: VoiceError,
        /** The capture the ear still holds for one retry; null when there is none. */
        val retry: CapturedAudioHandle? = null,
    ) : VoiceEarEvent
}
