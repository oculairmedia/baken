package ca.oculair.baken.data.voice.contract

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgementRequest
import ca.oculair.baken.data.voice.host.v2.turn.VoiceQuestion
import ca.oculair.baken.data.voice.host.v2.turn.VoiceQuestionKind
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * The laws of [VoiceDecisionModel]. Any implementation (the fake, the host's TypeSafe Jev adapter against a stub, another
 * provider) runs this spec by subclassing it with a factory:
 *
 * ```
 * class JevDecisionModelContractTest : VoiceDecisionModelContract({ JevDecisionModel(stubEngine) })
 * ```
 *
 * Laws: a model answers every question it was asked, or reports [VoiceJudgement.Unavailable] as a value, never throws for
 * being down; scores stay within 0..1; a choice answers exactly its criteria and they sum to 1; asking nothing is harmless;
 * the same request twice stays complete.
 */
internal abstract class VoiceDecisionModelContract(newModel: () -> VoiceDecisionModel) : FunSpec({
    val agent = VoiceAgentId("agent-a")
    val questions = listOf(
        VoiceQuestion("addressed", VoiceQuestionKind.SCORE, "Is the speaker talking to the assistant?"),
        VoiceQuestion("lookup", VoiceQuestionKind.YES_NO, "Does the request need current facts?"),
        VoiceQuestion("route", VoiceQuestionKind.CHOICE, "Which kind of request is it?", listOf("chat", "lookup", "action")),
    )
    fun request(vararg asked: VoiceQuestion) = VoiceJudgementRequest(
        VoiceText("what is the weather today"), agentId = agent, questions = asked.toList(),
    )

    test("every asked question is answered, or the whole judgement is unavailable") {
        when (val judgement = newModel().judge(request(*questions.toTypedArray()))) {
            VoiceJudgement.Unavailable -> Unit
            is VoiceJudgement.Answered -> {
                judgement.scores.keys shouldBe setOf("addressed", "lookup")
                judgement.choices.keys shouldBe setOf("route")
            }
        }
    }

    test("every probability is within 0..1") {
        val judgement = newModel().judge(request(*questions.toTypedArray()))
        if (judgement is VoiceJudgement.Answered) {
            val all = judgement.scores.values + judgement.choices.values.flatMap { it.values }
            all.all { it.value in 0.0..1.0 } shouldBe true
        }
    }

    test("a choice answers exactly its criteria and they sum to one") {
        val judgement = newModel().judge(request(questions[2]))
        if (judgement is VoiceJudgement.Answered) {
            val answer = judgement.choices.getValue("route")
            answer.keys shouldBe setOf("chat", "lookup", "action")
            (kotlin.math.abs(answer.values.sumOf { it.value } - 1.0) < SUM_TOLERANCE) shouldBe true
        }
    }

    test("asking nothing is harmless") {
        val judgement = newModel().judge(request())
        if (judgement is VoiceJudgement.Answered) {
            judgement.scores shouldBe emptyMap()
            judgement.choices shouldBe emptyMap()
        }
    }

    test("a repeated request stays complete") {
        val model = newModel()
        repeat(2) {
            val judgement = model.judge(request(questions[0], questions[1]))
            if (judgement is VoiceJudgement.Answered) judgement.scores.keys shouldBe setOf("addressed", "lookup")
        }
    }
}) {
    private companion object {
        const val SUM_TOLERANCE = 0.01
    }
}
