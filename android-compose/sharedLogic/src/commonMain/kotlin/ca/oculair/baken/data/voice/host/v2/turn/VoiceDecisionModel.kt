package ca.oculair.baken.data.voice.host.v2.turn

import ca.oculair.baken.data.voice.CapturedAudioHandle
import ca.oculair.baken.data.voice.VoiceActionDecision
import ca.oculair.baken.data.voice.VoiceActionKind
import ca.oculair.baken.data.voice.VoiceDecision
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import kotlin.jvm.JvmInline

/**
 * The pluggable decision seam: typed questions in, probabilities out. The host implements it (default: TypeSafe Jev with the
 * `typesafe-jev` service credential the host already stores; the key never leaves the host and no client calls it). A client
 * implements it only as a test double. It is an internal concern of the host: no method of the contract exposes a question
 * or a probability, only the resulting [VoiceDecisionOutcome] as a `decision` frame.
 */
internal interface VoiceDecisionModel {
    /**
     * Answers every question in [request]. A model that cannot answer returns
     * [VoiceJudgement.Unavailable], never throws for being down.
     */
    suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement
}

/** How a question is answered. */
internal enum class VoiceQuestionKind {
    /** One probability that the criterion holds (0..1). */
    SCORE,

    /** One probability per listed criterion, summing to 1. */
    CHOICE,

    /** The probability of yes. */
    YES_NO,
}

/** One typed question about an utterance. */
internal data class VoiceQuestion(
    /** The question's id, the key of its answer. */
    val id: String,
    /** What is asked. */
    val kind: VoiceQuestionKind,
    /** The question, in the model's terms. */
    val instructions: String,
    /** For a choice, the options; for a score, the labelled anchors; empty for yes or no. */
    val criteria: List<String> = emptyList(),
)

/** A probability from 0 to 1. */
@JvmInline
internal value class VoiceProbability(
    /** The probability, within 0..1. */
    val value: Double,
) {
    init {
        require(value in 0.0..1.0) { "VoiceProbability outside 0..1" }
    }
}

/** What the decision model sees. Prints no words. */
internal data class VoiceJudgementRequest(
    /** The transcript. */
    val utterance: VoiceText,
    /** The audio of the turn; set only when the settings' triage input is audio. */
    val audio: CapturedAudioHandle? = null,
    /** The previous exchange for a follow-up inside the window; bounded to 1200 characters. */
    val context: VoiceText? = null,
    /** The agent the turn is bound to. */
    val agentId: VoiceAgentId,
    /** The questions to answer. */
    val questions: List<VoiceQuestion>,
)

/** The model's answers. */
internal sealed interface VoiceJudgement {
    /** Answers by question id; a choice answers per criterion. */
    data class Answered(
        /** The probability of each score or yes-no question. */
        val scores: Map<String, VoiceProbability>,
        /** The probability of each criterion of each choice question. */
        val choices: Map<String, Map<String, VoiceProbability>> = emptyMap(),
    ) : VoiceJudgement

    /** The model could not answer (credential missing or refused, rate limited, down); the turn falls back to a plain answer. */
    data object Unavailable : VoiceJudgement
}

/** Turns a judgement into the route; pure, host tuning rather than a wire fact. */
internal fun interface VoiceTriagePolicy {
    /** The outcome for [judgement] of the questions the policy asked. */
    fun outcome(judgement: VoiceJudgement, liveAvailable: Boolean): VoiceDecisionOutcome
}

/** The typed route; the `decision` frame carries its [TurnRoute]. */
internal sealed interface VoiceDecisionOutcome {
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

    /** The grounded fast lookup. */
    data class Lookup(
        /** Whether a speculative run started on a partial transcript was kept. */
        val speculative: Boolean = false,
    ) : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.LOOKUP
    }

    /** A typed quick action. */
    data class QuickAction(
        /** The action. */
        val action: ca.oculair.baken.data.voice.host.v2.turn.QuickAction,
    ) : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.QUICK_ACTION
    }

    /** Needs a live call; [wantsSeedAudio] asks the client for the utterance's audio in `live.start`. */
    data class Escalate(
        /** Whether the call needs the utterance's audio. */
        val wantsSeedAudio: Boolean = false,
    ) : VoiceDecisionOutcome {
        override val route: TurnRoute = TurnRoute.ESCALATE
    }
}

/**
 * The loop's own [VoiceDecision] for this outcome, or null when the loop has none yet: [VoiceDecisionOutcome.Ignore] ends the turn
 * with nothing, and [VoiceDecisionOutcome.Escalate] is the escalate-to-call decision the engines add to the loop.
 */
internal fun VoiceDecisionOutcome.toVoiceDecision(): VoiceDecision? = when (this) {
    VoiceDecisionOutcome.Answer, is VoiceDecisionOutcome.Lookup -> VoiceDecision.Respond
    is VoiceDecisionOutcome.QuickAction -> VoiceDecision.Act(
        VoiceActionDecision(
            VoiceActionKind(action.kind.wire),
            buildMap {
                action.label?.let { put("label", it) }
                action.seconds?.let { put("seconds", it.toString()) }
                action.atEpochMs?.let { put("at_epoch_ms", it.toString()) }
                action.targetLabel?.let { put("target_label", it) }
            },
        ),
    )
    VoiceDecisionOutcome.Ignore, is VoiceDecisionOutcome.Escalate -> null
}
