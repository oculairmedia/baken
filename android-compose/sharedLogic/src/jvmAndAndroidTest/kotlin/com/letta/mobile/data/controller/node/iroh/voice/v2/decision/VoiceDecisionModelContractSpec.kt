package com.letta.mobile.data.controller.node.iroh.voice.v2.decision

import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceRefusal
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceTarget
import com.letta.mobile.data.servicecredentials.ServiceCredentialErrorCode
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.contract.VoiceDecisionModelContract
import com.letta.mobile.data.voice.contract.VoiceTriagePolicyContract
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionOutcome
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgementRequest
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import com.letta.mobile.data.voice.host.v2.turn.VoiceQuestionKind
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val KEY = "tsk-secret-key-value"
private val TARGET = ServiceTarget("https://typesafe.invalid", KEY, mapOf("model" to "jev-test"))
private val JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")

/** A mock TypeSafe server that answers every asked question the way Jev does: a `noul` probability or a choice table. */
private fun answeringEngine(noul: Double = 0.7): MockEngine = MockEngine { request ->
    respond(answersTo(request.body.toByteArray().decodeToString(), noul), HttpStatusCode.OK, JSON_HEADERS)
}

/** The Jev response to the request [body]. */
private fun answersTo(body: String, noul: Double = 0.7): String {
    val questions = Json.parseToJsonElement(body).jsonObject.getValue("questions").jsonObject
    val answers = questions.entries.joinToString(",") { (id, question) ->
        val body = question.jsonObject
        if (body.getValue("type").jsonPrimitive.content == "choice") {
            val names = body.getValue("criteria").jsonObject.keys
            val each = 1.0 / names.size
            "\"$id\":{\"type\":\"choice\",\"choice\":\"${names.first()}\",\"confidence\":$each,\"probabilities\":{" +
                names.joinToString(",") { "\"$it\":$each" } + "}}"
        } else {
            "\"$id\":{\"type\":\"noul\",\"noul\":$noul}"
        }
    }
    return """{"model":"jev-test","answers":{$answers}}"""
}

/** The Jev adapter over a mock TypeSafe server obeys every law of the decision seam. */
internal class JevVoiceDecisionModelContractSpec : VoiceDecisionModelContract({
    JevVoiceDecisionModel(answeringEngine()) { TARGET }
})

/** The Jev adapter with no stored key obeys them too: it is unavailable, never a failure. */
internal class UnconfiguredJevVoiceDecisionModelContractSpec : VoiceDecisionModelContract({
    JevVoiceDecisionModel(answeringEngine()) { throw ServiceRefusal(ServiceCredentialErrorCode.NOT_CONFIGURED) }
})

/** The host's triage policy obeys the policy laws over the questions it reads. */
internal class HostTriagePolicyContractSpec : VoiceTriagePolicyContract(
    { HostTriagePolicy() },
    HostVoiceQuestions.TRIAGE.map { it.id },
)

private val REQUEST = VoiceJudgementRequest(
    VoiceText("what's the weather like in toronto tomorrow"),
    agentId = VoiceAgentId("agent-a"),
    questions = HostVoiceQuestions.TRIAGE,
)

private fun jev(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
    JevVoiceDecisionModel(MockEngine(handler)) { TARGET }

/** What the Jev adapter sends and how it degrades. */
internal class JevVoiceDecisionModelTest : FunSpec({
    test("the stored key goes only in the Bearer header; the body carries the model, the words and one noul per question") {
        var auth: String? = null
        var sent: JsonObject? = null
        val model = JevVoiceDecisionModel(
            MockEngine { request ->
                auth = request.headers[HttpHeaders.Authorization]
                val text = request.body.toByteArray().decodeToString()
                sent = Json.parseToJsonElement(text).jsonObject
                respond(answersTo(text), HttpStatusCode.OK, JSON_HEADERS)
            },
        ) { TARGET }
        model.judge(REQUEST).shouldBeInstanceOf<VoiceJudgement.Answered>()
        auth shouldBe "Bearer $KEY"
        val body = requireNotNull(sent)
        body.toString() shouldNotContain KEY
        body.getValue("model").jsonPrimitive.content shouldBe "jev-test"
        body.getValue("questions").jsonObject.keys shouldBe HostVoiceQuestions.TRIAGE.map { it.id }.toSet()
        body.getValue("questions").jsonObject.values.map { it.jsonObject.getValue("type").jsonPrimitive.content }.toSet() shouldBe
            setOf("noul")
        body.getValue("state").jsonObject.getValue("utterance").jsonPrimitive.content shouldBe REQUEST.utterance.value
    }
    test("every upstream failure is unavailable, never an exception, and carries no body") {
        listOf(HttpStatusCode.Unauthorized, HttpStatusCode.TooManyRequests, HttpStatusCode.BadRequest, HttpStatusCode.InternalServerError)
            .forEach { status -> jev { respond("secret upstream words $KEY", status) }.judge(REQUEST) shouldBe VoiceJudgement.Unavailable }
    }
    test("a body that lacks an asked answer, or is not a probability, is unavailable") {
        listOf("""{"answers":{}}""", "not json", """{"answers":{"addressed":{"noul":"high"}}}""").forEach { body ->
            jev { respond(body, HttpStatusCode.OK, JSON_HEADERS) }.judge(REQUEST) shouldBe VoiceJudgement.Unavailable
        }
    }
    test("a probability slightly out of range is clamped") {
        val one = REQUEST.copy(questions = listOf(HostVoiceQuestions.ADDRESSED))
        val judgement = jev { respond("""{"answers":{"addressed":{"type":"noul","noul":1.0000001}}}""", HttpStatusCode.OK, JSON_HEADERS) }
            .judge(one).shouldBeInstanceOf<VoiceJudgement.Answered>()
        judgement.scores.getValue("addressed").value shouldBe 1.0
    }
    test("a choice question is read as its per-criterion probabilities") {
        val choice = REQUEST.copy(
            questions = listOf(
                HostVoiceQuestions.ADDRESSED.copy(id = "route", kind = VoiceQuestionKind.CHOICE, criteria = listOf("a", "b")),
            ),
        )
        val judgement = JevVoiceDecisionModel(answeringEngine()) { TARGET }.judge(choice).shouldBeInstanceOf<VoiceJudgement.Answered>()
        judgement.choices.getValue("route").keys shouldBe setOf("a", "b")
    }
    test("the adapter and its request print no key and no words") {
        JevVoiceDecisionModel(answeringEngine()) { TARGET }.toString() shouldNotContain KEY
        REQUEST.toString() shouldNotContain "toronto"
    }
})

/** The host policy's truth table. */
internal class HostTriagePolicyTest : FunSpec({
    fun judged(addressed: Double = 0.9, dialogue: Double = 0.1, lookup: Double = 0.1, agent: Double = 0.1) =
        VoiceJudgement.Answered(
            mapOf(
                "addressed" to VoiceProbability(addressed), "needs_dialogue" to VoiceProbability(dialogue),
                "needs_lookup" to VoiceProbability(lookup), "needs_agent" to VoiceProbability(agent),
            ),
        )
    val policy = HostTriagePolicy()

    test("not addressed is ignored, whatever else it says") {
        policy.outcome(judged(addressed = 0.1, dialogue = 0.9, lookup = 0.9), liveAvailable = true) shouldBe VoiceDecisionOutcome.Ignore
    }
    test("needing a conversation escalates before a lookup is considered, and is a plain answer without live calls") {
        policy.outcome(judged(dialogue = 0.8, lookup = 0.9), liveAvailable = true) shouldBe VoiceDecisionOutcome.Escalate()
        policy.outcome(judged(dialogue = 0.8, lookup = 0.9), liveAvailable = false) shouldBe VoiceDecisionOutcome.Answer
    }
    test("a lookup takes the grounded path and work for the agent is answered") {
        policy.outcome(judged(lookup = 0.9), liveAvailable = true) shouldBe VoiceDecisionOutcome.Lookup()
        policy.outcome(judged(agent = 0.9), liveAvailable = true) shouldBe VoiceDecisionOutcome.Answer
    }
    test("small talk escalates") {
        policy.outcome(judged(), liveAvailable = true) shouldBe VoiceDecisionOutcome.Escalate()
    }
    test("the closing check follows the closing probability and an unanswered one never ends a call") {
        policy.isClosing(VoiceJudgement.Answered(mapOf("closing" to VoiceProbability(0.95)))) shouldBe true
        policy.isClosing(VoiceJudgement.Answered(mapOf("closing" to VoiceProbability(0.05)))) shouldBe false
        policy.isClosing(VoiceJudgement.Unavailable) shouldBe false
    }
})
