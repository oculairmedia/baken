package ca.oculair.baken.data.voice.contract

import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionOutcome
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceProbability
import ca.oculair.baken.data.voice.host.v2.turn.VoiceTriagePolicy
import ca.oculair.baken.data.voice.host.v2.turn.toVoiceDecision
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll

/**
 * The laws of [VoiceTriagePolicy], for any policy and the question ids it reads ([scoreIds]). Laws: a model that could not
 * answer degrades to a plain answer; a call is never proposed while live calls are unavailable; a decision always exists for
 * any probabilities; and every outcome that the loop can act on maps to a loop decision.
 */
internal abstract class VoiceTriagePolicyContract(newPolicy: () -> VoiceTriagePolicy, scoreIds: List<String>) : FunSpec({
    val probability = Arb.int(0..PROBABILITY_STEPS).map { VoiceProbability(it.toDouble() / PROBABILITY_STEPS) }

    fun answered(values: List<VoiceProbability>) = VoiceJudgement.Answered(scoreIds.zip(values).toMap())

    test("an unavailable model degrades to a plain answer") {
        newPolicy().outcome(VoiceJudgement.Unavailable, liveAvailable = true) shouldBe VoiceDecisionOutcome.Answer
        newPolicy().outcome(VoiceJudgement.Unavailable, liveAvailable = false) shouldBe VoiceDecisionOutcome.Answer
    }

    test("a call is never proposed while live calls are unavailable") {
        checkAll(Arb.list3(probability, scoreIds.size)) { values ->
            (newPolicy().outcome(answered(values), liveAvailable = false) is VoiceDecisionOutcome.Escalate) shouldBe false
        }
    }

    test("every probability vector has a decision, and acting outcomes map to a loop decision") {
        checkAll(Arb.list3(probability, scoreIds.size)) { values ->
            val outcome = newPolicy().outcome(answered(values), liveAvailable = true)
            val actionable = outcome is VoiceDecisionOutcome.Answer || outcome is VoiceDecisionOutcome.Lookup ||
                outcome is VoiceDecisionOutcome.QuickAction
            (outcome.toVoiceDecision() != null) shouldBe actionable
        }
    }
})

/** Probabilities are generated in this many even steps over 0..1, so every value is finite and in range. */
private const val PROBABILITY_STEPS = 1_000
