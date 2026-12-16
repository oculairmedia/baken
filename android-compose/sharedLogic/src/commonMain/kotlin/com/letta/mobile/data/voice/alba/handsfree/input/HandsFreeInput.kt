package com.letta.mobile.data.voice.alba.handsfree.input

import com.letta.mobile.data.voice.alba.client.AlbaFailure
import com.letta.mobile.data.voice.alba.lease.LeaseLossReason
import com.letta.mobile.data.voice.alba.lease.TurnClaim
import com.letta.mobile.data.voice.alba.live.CallEnd
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.TriageResponse

/** How a direct answer ended. */
internal enum class DirectOutcome {
    /** Spoken (or done). */
    COMPLETED,

    /** Failed on the way. */
    FAILED,

    /** The sidecar refused the stream: the lease is gone. */
    LEASE_LOST,
}

/** Everything the hands-free machine reacts to. */
internal sealed interface HandsFreeInput {
    /** The person turned hands-free on. */
    data object Arm : HandsFreeInput

    /** The person turned hands-free off. */
    data object Disarm : HandsFreeInput

    /** "Tap to ask": behave like a wake; [takeover] makes this device the active one. */
    data class TapToAsk(val takeover: Boolean = true) : HandsFreeInput

    /** "Talk live": straight into a call, no triage. */
    data object TalkLive : HandsFreeInput

    /** End or cancel whatever is going on. */
    data object EndNow : HandsFreeInput

    /** A tap during the "ending" grace window. */
    data object KeepTalking : HandsFreeInput

    /** The microphone and wake word are up. */
    data object AudioReady : HandsFreeInput

    /** The microphone or wake word could not start. */
    data object AudioFailed : HandsFreeInput

    /** The answer to a select: [epoch] when granted; [reachable] false when the sidecar could not be asked. */
    data class SelectDone(val epoch: LeaseEpoch?, val reachable: Boolean = true) : HandsFreeInput

    /** The answer to a turn claim. */
    data class TurnDone(val claim: TurnClaim) : HandsFreeInput

    /** The device stopped owning the lease. */
    data class LeaseLost(val reason: LeaseLossReason) : HandsFreeInput

    /** The wake engine heard the phrase. */
    data object WakeDetected : HandsFreeInput

    /**
     * One microphone frame: its loudness [level] and duration, whether Alba's own audio is [playing]
     * and for how long it has been quiet ([quietForMs]), and whether Alba is [albaTalking] (loud audio
     * or words just now) or merely [albaAudible] (talking, or more than 0.15 s still buffered).
     */
    data class Mic(
        val level: Float,
        val ms: Int,
        val playing: Boolean = false,
        val quietForMs: Int = Int.MAX_VALUE,
        val albaTalking: Boolean = false,
        val albaAudible: Boolean = false,
    ) : HandsFreeInput

    /** Triage decided. */
    data class TriageDone(val response: TriageResponse) : HandsFreeInput

    /** Triage could not be completed (after its retries). */
    data class TriageFailed(val failure: AlbaFailure) : HandsFreeInput

    /** The direct answer ended. */
    data class DirectDone(val outcome: DirectOutcome) : HandsFreeInput

    /** The call's handshake arrived. */
    data object CallConnected : HandsFreeInput

    /** The call's mic gate opened: the user's speech now reaches the model. */
    data object MicGateOpened : HandsFreeInput

    /** The call ended. */
    data class CallEnded(val end: CallEnd) : HandsFreeInput

    /** Alba said [text] (a caption piece). */
    data class AlbaSaid(val text: AlbaText) : HandsFreeInput

    /** How many helper requests (lookups, actions) are in flight. */
    data class HelperPending(val count: Int) : HandsFreeInput

    /** The auto-end classifier answered for utterance [seq]. */
    data class UtteranceClassified(val seq: Long, val ending: Double, val question: Boolean, val words: Int) : HandsFreeInput

    /** Nothing has been playing for long enough: the wake detector may listen again. */
    data object Quiet : HandsFreeInput

    /** The person changed the settings. */
    data class SettingsChanged(val settings: com.letta.mobile.data.voice.alba.handsfree.AlbaHandsFreeSettings) : HandsFreeInput
}
