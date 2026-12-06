package com.letta.mobile.data.controller.node.iroh.voice.v2.decision

import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionOutcome
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import com.letta.mobile.data.voice.host.v2.turn.VoiceQuestion
import com.letta.mobile.data.voice.host.v2.turn.VoiceQuestionKind
import com.letta.mobile.data.voice.host.v2.turn.VoiceTriagePolicy

/**
 * The typed questions the host asks the decision model about one utterance. Their text is compiled in here, never taken from a
 * request; the ids are the keys of the answers.
 */
internal object HostVoiceQuestions {
    /** Whether the speaker is talking to the assistant at all. */
    val ADDRESSED: VoiceQuestion = VoiceQuestion(
        id = "addressed",
        kind = VoiceQuestionKind.YES_NO,
        instructions = "Someone just said a wake word to a voice assistant and then said this. Is the speaker actually " +
            "asking or telling the assistant something (a question, a task, or starting a conversation with it), rather " +
            "than background speech, talking to another person, TV or radio, filler, or an unfinished fragment?",
    )

    /** Whether the utterance needs a live back-and-forth rather than one reply. */
    val NEEDS_DIALOGUE: VoiceQuestion = VoiceQuestion(
        id = "needs_dialogue",
        kind = VoiceQuestionKind.YES_NO,
        instructions = "Does this need a live back-and-forth conversation with the assistant (chatting, a greeting that opens " +
            "a conversation, brainstorming, planning together, talking something through, emotional support, or a request " +
            "too vague to act on without a follow-up question), rather than one self-contained question or task that can " +
            "be answered or done in a single reply?",
        criteria = listOf(
            "Conversation, open-ended discussion, emotional talk, or needs clarification first",
            "A single self-contained question, lookup, or task with one clear answer",
        ),
    )

    /** Whether the answer needs outside facts looked up. */
    val NEEDS_LOOKUP: VoiceQuestion = VoiceQuestion(
        id = "needs_lookup",
        kind = VoiceQuestionKind.YES_NO,
        instructions = "Does answering this need current or outside facts that must be looked up (news, weather, events, " +
            "prices, opening hours, sports results), rather than knowledge the assistant already has or an action on the " +
            "user's own things?",
        criteria = listOf("Needs fresh facts from outside", "Answerable without looking anything up"),
    )

    /** Whether the utterance is work for the user's own agent (its memory, tools or tasks) rather than small talk. */
    val NEEDS_AGENT: VoiceQuestion = VoiceQuestion(
        id = "needs_agent",
        kind = VoiceQuestionKind.YES_NO,
        instructions = "Is this a question or task for the user's own agent (something that needs the agent's memory, its " +
            "tools or the user's own projects and tasks), rather than small talk or a question about the assistant itself?",
        criteria = listOf("Work for the user's agent", "Small talk or about the assistant itself"),
    )

    /** Whether the user is ending a live call. */
    val CLOSING: VoiceQuestion = VoiceQuestion(
        id = "closing",
        kind = VoiceQuestionKind.YES_NO,
        instructions = "This is a live voice conversation between a user and a voice assistant. Is the user ending the " +
            "conversation right now: saying goodbye or signalling they are finished talking with the assistant (for example " +
            "'thanks, that's all', 'bye', 'I'm good, thanks', 'talk later')? Answer no if the user continues, asks or starts " +
            "anything new (even after thanking), gives a backchannel such as 'okay', 'mm-hmm' or 'right', stops mid-thought, " +
            "or talks about being done with something else.",
        criteria = listOf(
            "The user is wrapping up and leaving the conversation now",
            "Anything else: continuing, a new request, a backchannel, an unfinished thought, or 'done' about another thing",
        ),
    )

    /** The questions of a hands-free turn's triage. */
    val TRIAGE: List<VoiceQuestion> = listOf(ADDRESSED, NEEDS_DIALOGUE, NEEDS_LOOKUP, NEEDS_AGENT)
}

/** The thresholds that turn probabilities into a route; host tuning, re-tuned on device. */
internal data class TriageThresholds(
    /** Below this, the speaker was not addressing the assistant. */
    val addressedMin: Double = 0.5,
    /** At or above this, the utterance needs a live conversation. */
    val dialogueMin: Double = 0.6,
    /** At or above this, the answer needs a lookup. */
    val lookupMin: Double = 0.5,
    /** At or above this, the utterance is work for the agent. */
    val agentMin: Double = 0.5,
    /** At or above this, the user is ending the call. */
    val closingMin: Double = 0.7,
)

/**
 * The host's [VoiceTriagePolicy] over [HostVoiceQuestions.TRIAGE], in the order of the contract's truth table: what was not
 * addressed is ignored, what needs a conversation escalates to a call, a lookup takes the grounded fast path, work for the agent
 * is answered, and the rest (small talk) escalates. Without live calls an escalation is a plain answer, and a model that could
 * not answer degrades to a plain answer. Typed quick actions have no question yet, so this policy never chooses one.
 */
internal class HostTriagePolicy(private val thresholds: TriageThresholds = TriageThresholds()) : VoiceTriagePolicy {
    override fun outcome(judgement: VoiceJudgement, liveAvailable: Boolean): VoiceDecisionOutcome {
        if (judgement !is VoiceJudgement.Answered) return VoiceDecisionOutcome.Answer
        fun p(question: VoiceQuestion): Double? = judgement.scores[question.id]?.value
        val addressed = p(HostVoiceQuestions.ADDRESSED) ?: return VoiceDecisionOutcome.Answer
        val escalate: VoiceDecisionOutcome = if (liveAvailable) VoiceDecisionOutcome.Escalate() else VoiceDecisionOutcome.Answer
        return when {
            addressed < thresholds.addressedMin -> VoiceDecisionOutcome.Ignore
            (p(HostVoiceQuestions.NEEDS_DIALOGUE) ?: 0.0) >= thresholds.dialogueMin -> escalate
            (p(HostVoiceQuestions.NEEDS_LOOKUP) ?: 0.0) >= thresholds.lookupMin -> VoiceDecisionOutcome.Lookup()
            (p(HostVoiceQuestions.NEEDS_AGENT) ?: 0.0) >= thresholds.agentMin -> VoiceDecisionOutcome.Answer
            else -> escalate
        }
    }

    /** Whether [judgement] of [HostVoiceQuestions.CLOSING] says the user is ending the call; an unanswered one never ends it. */
    fun isClosing(judgement: VoiceJudgement): Boolean {
        val closing: VoiceProbability = (judgement as? VoiceJudgement.Answered)?.scores?.get(HostVoiceQuestions.CLOSING.id) ?: return false
        return closing.value >= thresholds.closingMin
    }
}
