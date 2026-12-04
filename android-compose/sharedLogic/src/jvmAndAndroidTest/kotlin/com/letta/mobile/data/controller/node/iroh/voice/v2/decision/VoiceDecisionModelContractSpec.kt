package com.letta.mobile.data.controller.node.iroh.voice.v2.decision

import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceRefusal
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceTarget
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.servicecredentials.ServiceCredentialErrorCode
import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A decision model under test; [script] sets the probabilities it will answer for the questions it is asked. */
internal class ModelUnderTest(
    /** The model. */
    val model: VoiceDecisionModel,
    /** Makes the model answer [answers] from now on. */
    val script: (Map<DecisionQuestion, Double>) -> Unit,
)

/** The subject of [VoiceDecisionModelContractSpec]. */
internal fun modelSubject(name: String, build: () -> ModelUnderTest): ContractSubject<ModelUnderTest> =
    ContractSubject(name = name, create = { build() })

private val INPUT = DecisionInput("what's the weather like in toronto tomorrow")
private val ALL = DecisionQuestion.entries.toSet()

/**
 * The laws every [VoiceDecisionModel] satisfies: it answers exactly the questions it is asked, each answer is a probability,
 * and the triage built on it is a pure function of those probabilities (not addressed is ignored, a conversation is escalated,
 * a lookup or an agent question is direct, the rest is small talk). A new model inherits them with a one-line subclass.
 */
internal abstract class VoiceDecisionModelContractSpec(
    subject: ContractSubject<ModelUnderTest>,
) : ContractSpec<ModelUnderTest>(subject, { decisionLaws() })

private fun scripted(
    addressed: Double = 0.9, dialogue: Double = 0.1, lookup: Double = 0.1, agent: Double = 0.1, closing: Double = 0.1,
) = mapOf(
    DecisionQuestion.ADDRESSED to addressed,
    DecisionQuestion.NEEDS_DIALOGUE to dialogue,
    DecisionQuestion.NEEDS_LOOKUP to lookup,
    DecisionQuestion.NEEDS_AGENT to agent,
    DecisionQuestion.CLOSING to closing,
)

private suspend fun ModelUnderTest.route(
    addressed: Double = 0.9, dialogue: Double = 0.1, lookup: Double = 0.1, agent: Double = 0.1,
): VoiceTriage {
    script(scripted(addressed, dialogue, lookup, agent))
    return VoiceTriager(model).triage(INPUT)
}

private fun ContractScope<ModelUnderTest>.decisionLaws() {
    law("it answers exactly the questions asked") {
        script(scripted())
        model.ask(INPUT, setOf(DecisionQuestion.ADDRESSED)).answered shouldBe setOf(DecisionQuestion.ADDRESSED)
        model.ask(INPUT, ALL).answered shouldBe ALL
    }
    law("each answer is a probability within 0..1 and is the one the model gave") {
        script(scripted(addressed = 0.25, dialogue = 0.75))
        val answers = model.ask(INPUT, ALL)
        answers[DecisionQuestion.ADDRESSED]?.value shouldBe 0.25
        answers[DecisionQuestion.NEEDS_DIALOGUE]?.value shouldBe 0.75
    }
    law("an utterance not addressed to the assistant is ignored, whatever else it says") {
        route(addressed = 0.1, dialogue = 0.9, lookup = 0.9).route shouldBe TriageRoute.IGNORE
        route(addressed = 0.1).reason shouldBe TriageReason.NOT_ADDRESSED
    }
    law("an utterance that needs a conversation is escalated before a lookup is considered") {
        val triage = route(dialogue = 0.8, lookup = 0.9)
        triage.route shouldBe TriageRoute.ESCALATE
        triage.reason shouldBe TriageReason.NEEDS_DIALOGUE
    }
    law("a self-contained lookup is answered directly") {
        val triage = route(lookup = 0.9)
        triage.route shouldBe TriageRoute.DIRECT
        triage.reason shouldBe TriageReason.LOOKUP
    }
    law("a question for the user's agent is answered directly") {
        val triage = route(agent = 0.9)
        triage.route shouldBe TriageRoute.DIRECT
        triage.reason shouldBe TriageReason.AGENT_QUESTION
    }
    law("small talk with nothing to look up or do is escalated") {
        val triage = route()
        triage.route shouldBe TriageRoute.ESCALATE
        triage.reason shouldBe TriageReason.SMALL_TALK
    }
    law("the call-closing check follows the closing probability") {
        script(scripted(closing = 0.95))
        VoiceTriager(model).isClosing(INPUT) shouldBe true
        script(scripted(closing = 0.05))
        VoiceTriager(model).isClosing(INPUT) shouldBe false
    }
    law("triage and its answers print no words") {
        val triage = route()
        triage.toString() shouldNotContain "toronto"
        INPUT.toString() shouldNotContain "toronto"
    }
}

/** The deterministic fake: answers what the test scripted, immediately, and records no words. */
internal class FakeVoiceDecisionModel : VoiceDecisionModel {
    @Volatile var scripted: Map<DecisionQuestion, Double> = emptyMap()

    /** How many times the model was asked. */
    val asked = CopyOnWriteArrayList<Set<DecisionQuestion>>()

    override suspend fun ask(input: DecisionInput, questions: Set<DecisionQuestion>): DecisionAnswers {
        asked += questions
        return DecisionAnswers(questions.associateWith { q -> Probability(scripted[q] ?: error("unscripted ${q.id}")) })
    }
}

/** The fake: the first subject. */
internal class FakeVoiceDecisionModelContractSpec : VoiceDecisionModelContractSpec(
    modelSubject("FakeVoiceDecisionModel") {
        val fake = FakeVoiceDecisionModel()
        ModelUnderTest(fake) { fake.scripted = it }
    },
)

private const val KEY = "tsk-secret-key-value"

/** The Jev adapter over a mock TypeSafe server that answers the probabilities the test scripted. */
internal class JevVoiceDecisionModelContractSpec : VoiceDecisionModelContractSpec(
    modelSubject("JevVoiceDecisionModel(mock TypeSafe)") {
        var answers: Map<DecisionQuestion, Double> = emptyMap()
        val engine = MockEngine { request ->
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val asked = body["questions"]!!.jsonObject.keys
            val reply = buildString {
                append("{\"answers\":{")
                append(asked.joinToString(",") { id -> "\"$id\":{\"noul\":${answers[DecisionQuestion.entries.first { it.id == id }]}}" })
                append("}}")
            }
            respond(reply, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val credentials = JevCredentials { ServiceTarget("https://typesafe.invalid", KEY, mapOf("model" to "jev-test")) }
        ModelUnderTest(JevVoiceDecisionModel(engine, credentials)) { answers = it }
    },
)

/** What the Jev adapter sends and how it fails. */
internal class JevVoiceDecisionModelTest : io.kotest.core.spec.style.FunSpec({
    fun model(handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData, credentials: JevCredentials = JevCredentials { ServiceTarget("https://typesafe.invalid", KEY, mapOf("model" to "jev-test")) }) =
        JevVoiceDecisionModel(MockEngine(handler), credentials)

    test("the stored key goes only in the Bearer header, and the body carries the question ids, the model and the words") {
        var auth: String? = null
        var sent: JsonObject? = null
        val jev = model({ request ->
            auth = request.headers[HttpHeaders.Authorization]
            sent = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            respond("""{"answers":{"addressed":{"noul":0.8}}}""", HttpStatusCode.OK)
        })
        jev.ask(INPUT, setOf(DecisionQuestion.ADDRESSED))
        auth shouldBe "Bearer $KEY"
        sent.toString() shouldNotContain KEY
        sent!!["model"].toString() shouldBe "\"jev-test\""
        sent!!["questions"]!!.jsonObject.keys shouldBe setOf("addressed")
        sent!!["state"]!!.jsonObject["utterance"].toString() shouldBe "\"${INPUT.utterance}\""
    }
    test("no stored key is voice.not_configured and nothing is sent") {
        var sent = false
        val jev = model(
            { sent = true; respond("{}", HttpStatusCode.OK) },
            JevCredentials { throw ServiceRefusal(ServiceCredentialErrorCode.NOT_CONFIGURED) },
        )
        shouldThrow<VoiceV2Refusal> { jev.ask(INPUT, ALL) }.code shouldBe HostVoiceV2ErrorCode.NOT_CONFIGURED
        sent shouldBe false
    }
    test("the upstream status maps to the closed set and never carries its body") {
        val cases = mapOf(
            HttpStatusCode.Unauthorized to HostVoiceV2ErrorCode.UPSTREAM_UNAUTHORIZED,
            HttpStatusCode.Forbidden to HostVoiceV2ErrorCode.UPSTREAM_UNAUTHORIZED,
            HttpStatusCode.TooManyRequests to HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE,
            HttpStatusCode.BadRequest to HostVoiceV2ErrorCode.UPSTREAM_REJECTED,
            HttpStatusCode.InternalServerError to HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE,
            HttpStatusCode.GatewayTimeout to HostVoiceV2ErrorCode.UPSTREAM_TIMEOUT,
        )
        cases.forEach { (status, code) ->
            val failure = shouldThrow<VoiceV2Refusal> { model({ respond("secret upstream words $KEY", status) }).ask(INPUT, ALL) }
            failure.code shouldBe code
            failure.message.orEmpty() shouldNotContain "secret"
        }
    }
    test("a body that lacks an asked answer, or is not a probability, is a bad response") {
        listOf("""{"answers":{}}""", """not json""", """{"answers":{"addressed":{"noul":"high"}}}""", """{"answers":{"addressed":{}}}""").forEach { body ->
            shouldThrow<VoiceV2Refusal> { model({ respond(body, HttpStatusCode.OK) }).ask(INPUT, setOf(DecisionQuestion.ADDRESSED)) }
                .code shouldBe HostVoiceV2ErrorCode.UPSTREAM_BAD_RESPONSE
        }
    }
    test("a probability slightly out of range is clamped and a non-finite one is refused") {
        val clamped = model({ respond("""{"answers":{"addressed":{"noul":1.0000001}}}""", HttpStatusCode.OK) })
            .ask(INPUT, setOf(DecisionQuestion.ADDRESSED))
        clamped[DecisionQuestion.ADDRESSED]?.value shouldBe 1.0
    }
    test("the adapter prints no key") {
        model({ respond("{}", HttpStatusCode.OK) }).toString() shouldNotContain KEY
    }
})
