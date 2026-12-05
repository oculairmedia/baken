package com.letta.mobile.data.voice.contract

import com.letta.mobile.data.voice.host.v2.turn.QuickAction
import com.letta.mobile.data.voice.host.v2.turn.QuickActionKind
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionOutcome
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgementRequest
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import com.letta.mobile.data.voice.host.v2.turn.VoiceQuestionKind
import com.letta.mobile.data.voice.host.v2.turn.VoiceTriagePolicy

/** A decision model that answers every question with fixed probabilities; the reference the contract spec runs against. */
internal class FakeVoiceDecisionModel(private val score: Double = 0.5) : VoiceDecisionModel {
    override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
        val scores = request.questions.filter { it.kind != VoiceQuestionKind.CHOICE }.associate { it.id to VoiceProbability(score) }
        val choices = request.questions.filter { it.kind == VoiceQuestionKind.CHOICE }.associate { question ->
            val each = 1.0 / question.criteria.size.coerceAtLeast(1)
            question.id to question.criteria.associateWith { VoiceProbability(each) }
        }
        return VoiceJudgement.Answered(scores, choices)
    }
}

/** A decision model that is down. */
internal object DownVoiceDecisionModel : VoiceDecisionModel {
    override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement = VoiceJudgement.Unavailable
}

/** A small reference policy over `addressed`, `needs_dialogue`, `needs_lookup`, `timer` scores, in the order of the host's truth table. */
internal class ReferenceTriagePolicy : VoiceTriagePolicy {
    override fun outcome(judgement: VoiceJudgement, liveAvailable: Boolean): VoiceDecisionOutcome {
        if (judgement !is VoiceJudgement.Answered) return VoiceDecisionOutcome.Answer
        val addressed = judgement.scores["addressed"]?.value ?: 1.0
        val dialogue = judgement.scores["needs_dialogue"]?.value ?: 0.0
        val lookup = judgement.scores["needs_lookup"]?.value ?: 0.0
        val timer = judgement.scores["timer"]?.value ?: 0.0
        return when {
            timer >= TIMER -> VoiceDecisionOutcome.QuickAction(QuickAction(QuickActionKind.TIMER_SET))
            addressed < ADDRESSED -> VoiceDecisionOutcome.Ignore
            dialogue >= DIALOGUE && liveAvailable -> VoiceDecisionOutcome.Escalate()
            lookup >= LOOKUP -> VoiceDecisionOutcome.Lookup()
            else -> VoiceDecisionOutcome.Answer
        }
    }

    private companion object {
        const val TIMER = 0.7
        const val ADDRESSED = 0.5
        const val DIALOGUE = 0.6
        const val LOOKUP = 0.7
    }
}
