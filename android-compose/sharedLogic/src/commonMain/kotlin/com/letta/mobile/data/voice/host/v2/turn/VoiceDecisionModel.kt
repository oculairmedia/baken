package com.letta.mobile.data.voice.host.v2.turn

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.CapturedAudioHandle
import com.letta.mobile.data.voice.VoiceText

/**
 * The triage seam: what decides whether an utterance is for the agent, how to answer it, and whether it needs a live call.
 * The host implements it in front of the voice host's typed-question model; clients implement it only as a test double.
 */
interface VoiceDecisionModel {
    /** Decides [request]. Failures are [VoiceDecisionOutcome.Unavailable], never thrown for an engine being down. */
    suspend fun decide(request: VoiceDecisionRequest): VoiceDecisionOutcome
}

/** What the decision model sees. Prints no words. */
data class VoiceDecisionRequest(
    /** The transcript. */
    val utterance: VoiceText,
    /** The audio of the turn; set only when the settings' triage input is audio. */
    val audio: CapturedAudioHandle? = null,
    /** The previous exchange for a follow-up inside the window; bounded to 1200 characters. */
    val context: VoiceText? = null,
    /** The agent the turn is bound to. */
    val agentId: AgentId,
    /** True when a live call can be started now (so escalation is possible). */
    val liveAvailable: Boolean,
)

/** The typed route; the `decision` frame carries its [TurnRoute]. */
sealed interface VoiceDecisionOutcome {
    /** The route this outcome puts on the wire. */
    val route: TurnRoute

    /** Not addressed to the agent. */
    data object Ignore : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.IGNORE
    }

    /** A direct, self-contained answer. */
    data object Answer : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.ANSWER
    }

    /** The grounded fast lookup; [speculative] when an early run was kept. */
    data class Lookup(
        /** Whether a speculative run started on a partial transcript was kept. */
        val speculative: Boolean = false,
    ) : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.LOOKUP
    }

    /** A typed quick action. */
    data class QuickAction(
        /** The action. */
        val action: com.letta.mobile.data.voice.host.v2.turn.QuickAction,
    ) : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.QUICK_ACTION
    }

    /** Needs a live call; [wantsSeedAudio] asks the client for the turn's audio in `live.start`. */
    data class Escalate(
        /** Whether the call needs the utterance's audio. */
        val wantsSeedAudio: Boolean = false,
    ) : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.ESCALATE
    }

    /** The engine could not decide; the turn falls back to [Answer]. */
    data object Unavailable : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.ANSWER
    }
}
