package com.letta.mobile.data.voice.alba.handsfree.effect

import com.letta.mobile.data.voice.alba.AlbaFallbackReason
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.AutoEndKind
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageRid
import com.letta.mobile.data.voice.alba.wire.TriageSeed

/** What started a capture. */
internal enum class CaptureOrigin {
    /** The wake phrase. */
    WAKE,

    /** "Tap to ask". */
    TAP,

    /** Speech inside the follow-up window. */
    FOLLOWUP,
}

/** Why the device asks the sidecar to select it. */
internal enum class SelectWhy {
    /** Hands-free turned on. */
    ARM,

    /** "Tap to ask". */
    TAP,

    /** "Talk live". */
    TALK_LIVE,
}

/** A short tone the hands-free mode plays at the person's attention points. */
enum class ChimeTone {
    /** Listening / turn granted. */
    UP,

    /** Failure. */
    DOWN,

    /** Nothing happened (no speech, ignored). */
    SOFT,
}

/** Why a call is being ended from this side. */
internal enum class EndCallWhy {
    /** The person ended it. */
    USER_END,

    /** Nothing happened for the idle time. */
    IDLE,

    /** The classifier decided the conversation was over. */
    CONVERSATION_OVER,

    /** The lease was lost. */
    LEASE_LOST,

    /** Hands-free was turned off. */
    DISARM,
}

/** What the machine asks its driver to do. */
internal sealed interface HandsFreeEffect {
    /** Open the microphone, and the wake engine when [needWake] (hands-free); a manual start needs only the microphone. */
    data class OpenAudio(val needWake: Boolean) : HandsFreeEffect

    /** Release the microphone and the wake engine. */
    data object CloseAudio : HandsFreeEffect

    /** Forget the wake detector's buffered audio. */
    data object ResetWake : HandsFreeEffect

    /** Ask the sidecar to select this device. */
    data class Select(val why: SelectWhy) : HandsFreeEffect

    /** Ask the sidecar for this turn (in parallel with the capture). */
    data object ClaimTurn : HandsFreeEffect

    /** Release the lease. */
    data object ReleaseLease : HandsFreeEffect

    /** Start capturing with [prerollMs] of audio from before now. */
    data class StartCapture(val rid: TriageRid, val origin: CaptureOrigin, val prerollMs: Int) : HandsFreeEffect

    /** Upload the capture so far as a speculative partial; [pause] marks a 300 ms pause. */
    data class SendPartial(val rid: TriageRid, val pause: Boolean) : HandsFreeEffect

    /** Throw the capture away; nothing is uploaded. */
    data object DiscardCapture : HandsFreeEffect

    /** Upload the capture for triage, trimming trailing silence to 250 ms. [withContext] attaches the last exchange (follow-ups). */
    data class Triage(val rid: TriageRid, val takeover: Boolean, val trimSilenceMs: Int, val withContext: Boolean) : HandsFreeEffect

    /** Run the direct answer: speak the ack, the job's speech or the action. */
    data class RunDirect(val response: TriageResponse) : HandsFreeEffect

    /** Open the live call; [seed] says how its first utterance arrives (null: a manual call). */
    data class StartCall(val origin: CaptureOrigin?, val seed: TriageSeed?, val rid: TriageRid?) : HandsFreeEffect

    /** End the call. */
    data class EndCall(val why: EndCallWhy) : HandsFreeEffect

    /** Cancel the direct answer in flight (closing its speech stream cancels the job). */
    data object AbortDirect : HandsFreeEffect

    /** Silence anything the device is speaking. */
    data object StopTts : HandsFreeEffect

    /** Play a tone (the driver honours the chime setting). */
    data class Chime(val tone: ChimeTone) : HandsFreeEffect

    /** Wait until nothing plays, then feed back [com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput.Quiet]. */
    data object AwaitQuiet : HandsFreeEffect

    /** Classify the user's last utterance: the last [durationMs] of live microphone audio, with the tail of what Alba said. */
    data class ClassifyUtterance(val seq: Long, val durationMs: Long, val assistantLast: AlbaText) : HandsFreeEffect

    /** Report what auto-end did. */
    data class ReportAutoEnd(val kind: AutoEndKind, val reason: String, val ms: Long) : HandsFreeEffect

    /** Leave Alba for the cascade voice mode. */
    data class Fallback(val reason: AlbaFallbackReason) : HandsFreeEffect
}
