package com.letta.mobile.data.controller.node.iroh.voice.v2.decision

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure

/** A probability from 0 to 1: how likely a typed yes/no question's answer is yes. */
@JvmInline
value class Probability(
    /** The probability, within 0..1. */
    val value: Double,
) {
    init {
        require(value in 0.0..1.0) { "Probability outside 0..1" }
    }

    /** Whether this probability is at least [threshold]. */
    fun atLeast(threshold: Probability): Boolean = value >= threshold.value

    /** Shared and checked constructors. */
    companion object {
        /** Certain no. */
        val Never: Probability = Probability(0.0)

        /** Certain yes. */
        val Always: Probability = Probability(1.0)

        /** [raw] as a probability, clamped into 0..1; null for NaN or an infinite value. Used at the wire boundary only. */
        fun clamped(raw: Double): Probability? = if (raw.isNaN() || raw.isInfinite()) null else Probability(raw.coerceIn(0.0, 1.0))
    }
}

/**
 * One typed yes/no question put to the decision model about an utterance. The [id] is the question's key
 * on the wire and the model answers with a [Probability] for it; [instructions] and the optional criteria
 * are compiled into the host, never taken from a request.
 */
enum class DecisionQuestion(
    /** The question's key in the request and the answers. */
    val id: String,
    /** What the model is asked, in plain words. */
    val instructions: String,
    /** What a yes means; null leaves the model to read the instructions alone. */
    val whenTrue: String? = null,
    /** What a no means; null leaves the model to read the instructions alone. */
    val whenFalse: String? = null,
) {
    /** Whether the speaker is talking to the assistant at all. */
    ADDRESSED(
        id = "addressed",
        instructions = "Someone just said a wake word to a voice assistant and then said this. Is the speaker actually " +
            "asking or telling the assistant something (a question, a task, or starting a conversation with it), rather " +
            "than background speech, talking to another person, TV or radio, filler, or an unfinished fragment?",
    ),

    /** Whether the utterance needs a live back-and-forth rather than one reply. */
    NEEDS_DIALOGUE(
        id = "needs_dialogue",
        instructions = "Does this need a live back-and-forth conversation with the assistant (chatting, a greeting that opens " +
            "a conversation, brainstorming, planning together, talking something through, emotional support, or a request " +
            "too vague to act on without a follow-up question), rather than one self-contained question or task that can " +
            "be answered or done in a single reply?",
        whenTrue = "Conversation, open-ended discussion, emotional talk, or needs clarification first",
        whenFalse = "A single self-contained question, lookup, or task with one clear answer",
    ),

    /** Whether the answer needs outside facts looked up. */
    NEEDS_LOOKUP(
        id = "needs_lookup",
        instructions = "Does answering this need current or outside facts that must be looked up (news, weather, events, " +
            "prices, opening hours, sports results), rather than knowledge the assistant already has or an action on the " +
            "user's own things?",
        whenTrue = "Needs fresh facts from outside",
        whenFalse = "Answerable without looking anything up",
    ),

    /** Whether the utterance is for the user's own agent (its memory, tools or tasks) rather than chit-chat. */
    NEEDS_AGENT(
        id = "needs_agent",
        instructions = "Is this a question or task for the user's own agent (something that needs the agent's memory, its " +
            "tools or the user's own projects and tasks), rather than small talk or a question about the assistant itself?",
        whenTrue = "Work for the user's agent",
        whenFalse = "Small talk or about the assistant itself",
    ),

    /** Whether the user is ending the call. */
    CLOSING(
        id = "closing",
        instructions = "This is a live voice conversation between a user and a voice assistant. Is the user ending the " +
            "conversation right now: saying goodbye or signalling they are finished talking with the assistant (for example " +
            "'thanks, that's all', 'bye', 'I'm good, thanks', 'talk later')? Answer no if the user continues, asks or starts " +
            "anything new (even after thanking), gives a backchannel such as 'okay', 'mm-hmm' or 'right', stops mid-thought, " +
            "or talks about being done with something else.",
        whenTrue = "The user is wrapping up and leaving the conversation now",
        whenFalse = "Anything else: continuing, a new request, a backchannel, an unfinished thought, or 'done' about another thing",
    ),
}

/**
 * What the decision model is asked about: the [utterance] and, optionally, the exchange before it. Both
 * are the person's words: never log, store or print them.
 */
class DecisionInput(
    /** The words just spoken. */
    val utterance: String,
    /** The last exchange for context, or null. */
    val previousExchange: String? = null,
) {
    override fun toString(): String = "DecisionInput(utteranceChars=${utterance.length}, hasContext=${previousExchange != null})"
}

/** The model's answer to a set of questions: a [Probability] for each one it answered. */
class DecisionAnswers(private val byQuestion: Map<DecisionQuestion, Probability>) {
    /** The probability for [question]. */
    operator fun get(question: DecisionQuestion): Probability? = byQuestion[question]

    /** The questions answered. */
    val answered: Set<DecisionQuestion> get() = byQuestion.keys

    override fun toString(): String = "DecisionAnswers(answered=${byQuestion.keys.map { it.id }})"
}

/**
 * The pluggable decision model behind the voice host: it answers typed yes/no questions about an utterance
 * with probabilities, and the host turns them into a [VoiceTriage]. The default is TypeSafe Jev
 * ([JevVoiceDecisionModel]); anything that answers the same questions can replace it.
 *
 * Contract: [ask] answers exactly the questions it is given (every one, or fails); a probability is within
 * 0..1; a failure is a [VoiceV2Refusal] with a closed code and no text; an unconfigured model fails with
 * `voice.not_configured`, never a guess; cancellation is honoured; the utterance is not logged or kept.
 */
internal interface VoiceDecisionModel {
    /** Puts [questions] about [input] to the model and returns its answers. Throws [VoiceV2Refusal]. */
    suspend fun ask(input: DecisionInput, questions: Set<DecisionQuestion>): DecisionAnswers
}

/** What the host does with one utterance. */
enum class TriageRoute {
    /** Not for the assistant: nothing is done and nothing is spoken. */
    IGNORE,

    /** One self-contained request: a turn in the agent's conversation and its answer spoken back. */
    DIRECT,

    /** Needs a back-and-forth: the client is told to open a live call. */
    ESCALATE,
    ;

    /** The wire strings (raw at the boundary only) and their reading. */
    companion object {
        /** The route [wire] names, or null for a string this build does not know. */
        fun fromWire(wire: String?): TriageRoute? = entries.firstOrNull { it.wire == wire }

        private val TriageRoute.wire: String get() = name.lowercase()

        /** The wire string of [route]. */
        fun toWire(route: TriageRoute): String = route.wire
    }
}

/** Why a [TriageRoute] was chosen; the closest reading of the probabilities. */
enum class TriageReason {
    /** The speaker was not talking to the assistant. */
    NOT_ADDRESSED,

    /** The utterance needs a back-and-forth. */
    NEEDS_DIALOGUE,

    /** The answer needs outside facts. */
    LOOKUP,

    /** The utterance is work for the user's agent. */
    AGENT_QUESTION,

    /** Small talk or a question about the assistant. */
    SMALL_TALK,
}

/** A triage: the chosen [route] and why, with the probabilities it rests on (never the words). */
class VoiceTriage(
    /** What the host does. */
    val route: TriageRoute,
    /** Why. */
    val reason: TriageReason,
    /** The answers the route rests on. */
    val answers: DecisionAnswers,
) {
    override fun toString(): String = "VoiceTriage(route=$route, reason=$reason)"
}

/** The thresholds that turn probabilities into a route. Tuned like the sidecar's; re-tune on device. */
internal data class TriageThresholds(
    /** Below this, the speaker was not addressing the assistant. */
    val addressedMin: Probability = Probability(0.5),
    /** At or above this, the utterance needs a live conversation. */
    val dialogueMin: Probability = Probability(0.6),
    /** At or above this, the answer needs a lookup. */
    val lookupMin: Probability = Probability(0.5),
    /** At or above this, the utterance is work for the agent. */
    val agentMin: Probability = Probability(0.5),
    /** At or above this, the user is ending the call. */
    val closingMin: Probability = Probability(0.7),
)

/** Turns the model's answers into the host's decisions. */
internal class VoiceTriager(
    private val model: VoiceDecisionModel,
    private val thresholds: TriageThresholds = TriageThresholds(),
) {
    /**
     * The route for [input]: ignore what was not addressed, escalate what needs dialogue, answer a lookup or
     * an agent question directly, and escalate the rest as small talk. Throws [VoiceV2Refusal].
     */
    suspend fun triage(input: DecisionInput): VoiceTriage {
        val answers = model.ask(input, TRIAGE_QUESTIONS)
        fun p(question: DecisionQuestion): Probability = answers[question] ?: throw VoiceV2Refusal(VoiceV2Failure.UPSTREAM_BAD_RESPONSE)
        val (route, reason) = when {
            !p(DecisionQuestion.ADDRESSED).atLeast(thresholds.addressedMin) -> TriageRoute.IGNORE to TriageReason.NOT_ADDRESSED
            p(DecisionQuestion.NEEDS_DIALOGUE).atLeast(thresholds.dialogueMin) -> TriageRoute.ESCALATE to TriageReason.NEEDS_DIALOGUE
            p(DecisionQuestion.NEEDS_LOOKUP).atLeast(thresholds.lookupMin) -> TriageRoute.DIRECT to TriageReason.LOOKUP
            p(DecisionQuestion.NEEDS_AGENT).atLeast(thresholds.agentMin) -> TriageRoute.DIRECT to TriageReason.AGENT_QUESTION
            else -> TriageRoute.ESCALATE to TriageReason.SMALL_TALK
        }
        return VoiceTriage(route, reason, answers)
    }

    /** Whether [input], the newest line of a live call, ends it. Throws [VoiceV2Refusal]. */
    suspend fun isClosing(input: DecisionInput): Boolean {
        val answers = model.ask(input, setOf(DecisionQuestion.CLOSING))
        val closing = answers[DecisionQuestion.CLOSING] ?: throw VoiceV2Refusal(VoiceV2Failure.UPSTREAM_BAD_RESPONSE)
        return closing.atLeast(thresholds.closingMin)
    }

    private companion object {
        val TRIAGE_QUESTIONS: Set<DecisionQuestion> = setOf(
            DecisionQuestion.ADDRESSED, DecisionQuestion.NEEDS_DIALOGUE, DecisionQuestion.NEEDS_LOOKUP, DecisionQuestion.NEEDS_AGENT,
        )
    }
}
