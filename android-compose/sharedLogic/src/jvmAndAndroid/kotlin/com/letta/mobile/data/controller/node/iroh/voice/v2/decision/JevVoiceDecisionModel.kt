package com.letta.mobile.data.controller.node.iroh.voice.v2.decision

import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceRefusal
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceTarget
import com.letta.mobile.data.controller.node.iroh.servicecredentials.TypeSafeJevAdapter
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgementRequest
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import com.letta.mobile.data.voice.host.v2.turn.VoiceQuestion
import com.letta.mobile.data.voice.host.v2.turn.VoiceQuestionKind
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import java.io.IOException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Where the Jev decision model finds the host's stored TypeSafe credential. */
internal fun interface JevCredentials {
    /** The stored target. Throws [ServiceRefusal] (`service.not_configured` when no key is stored). */
    suspend fun target(): ServiceTarget
}

/**
 * The default [VoiceDecisionModel]: TypeSafe Jev (`POST /v1/systemone`, typed questions in, probabilities out), called with the
 * key the host already stores for the `typesafe-jev` service ([credentials]). The key is read per call, sent only as the Bearer
 * header of the one request to the stored address, and appears in no result, log or error.
 *
 * A yes-no or score question is a Jev `noul` (the probability that it holds; two criteria become its true and false), a choice is
 * a Jev `choice` read as its per-criterion probabilities. The person's words go to TypeSafe because that is what a judgement is;
 * nothing is logged or kept. As the seam requires, a model that cannot answer (no credential, refused, rate limited, down, an
 * answer of the wrong shape) is [VoiceJudgement.Unavailable], never an exception; telemetry records why, as a code.
 */
internal class JevVoiceDecisionModel(
    engine: HttpClientEngine,
    private val credentials: JevCredentials,
) : VoiceDecisionModel {
    private val client = HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
        }
    }

    override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
        if (request.questions.isEmpty()) return VoiceJudgement.Answered(emptyMap())
        val target = try {
            credentials.target()
        } catch (refusal: ServiceRefusal) {
            return unavailable(refusal.code.wire)
        }
        val body = requestBody(request, target.config[TypeSafeJevAdapter.MODEL_KEY] ?: DEFAULT_MODEL)
        val text = post(target, body) ?: return VoiceJudgement.Unavailable
        return read(text, request.questions) ?: unavailable(BAD_RESPONSE)
    }

    override fun toString(): String = "JevVoiceDecisionModel"

    private suspend fun post(target: ServiceTarget, body: JsonObject): String? {
        val response = try {
            client.post("${target.baseUrl.trimEnd('/')}$SYSTEM_ONE_PATH") {
                header(HttpHeaders.Authorization, "Bearer ${target.secret}")
                setBody(TextContent(body.toString(), ContentType.Application.Json))
            }
        } catch (expectedFailure: IOException) {
            // Ktor's connect, socket and request timeouts are IOExceptions too.
            unavailable(UNREACHABLE)
            return null
        }
        if (response.status != HttpStatusCode.OK) {
            unavailable("http_${response.status.value}")
            return null
        }
        return response.bodyAsText()
    }

    private fun unavailable(why: String): VoiceJudgement {
        Telemetry.event(TAG, "judge.unavailable", "reason" attr why)
        return VoiceJudgement.Unavailable
    }

    internal companion object {
        private const val TAG = "VoiceHost"
        private const val DEFAULT_MODEL = "jev-latest"
        private const val SYSTEM_ONE_PATH = "/v1/systemone"
        private const val NOUL = "noul"
        private const val CHOICE = "choice"
        private const val PROBABILITIES = "probabilities"
        private const val CONNECT_TIMEOUT_MS = 3_000L
        private const val REQUEST_TIMEOUT_MS = 6_000L
        private const val CONTEXT_CHARS = 1_200
        private const val UNREACHABLE = "unreachable"
        private const val BAD_RESPONSE = "bad_response"
        private const val NOUL_CRITERIA = 2

        /** The request body: the words as state, the model, and one typed question per id. */
        internal fun requestBody(request: VoiceJudgementRequest, model: String): JsonObject = buildJsonObject {
            putJsonObject("state") {
                put("utterance", request.utterance.value)
                request.context?.let { put("previous_exchange", it.value.takeLast(CONTEXT_CHARS)) }
            }
            put("model", model)
            putJsonObject("questions") { request.questions.forEach { question -> put(question.id, questionOf(question)) } }
        }

        private fun questionOf(question: VoiceQuestion): JsonObject = buildJsonObject {
            put("instructions", question.instructions)
            if (question.kind == VoiceQuestionKind.CHOICE) {
                put("type", CHOICE)
                putJsonObject("criteria") { question.criteria.forEach { put(it, it) } }
            } else {
                put("type", NOUL)
                if (question.criteria.size == NOUL_CRITERIA) {
                    putJsonObject("criteria") {
                        put("true", question.criteria[0])
                        put("false", question.criteria[1])
                    }
                }
            }
        }

        /** Every asked question's answer, or null when any is missing or not a probability. */
        internal fun read(text: String, questions: List<VoiceQuestion>): VoiceJudgement.Answered? {
            val answers = runCatching { LettaJson.wire.parseToJsonElement(text).jsonObject["answers"]?.jsonObject }.getOrNull()
            val (choiceQuestions, scoreQuestions) = questions.partition { it.kind == VoiceQuestionKind.CHOICE }
            val scores = scoreQuestions.mapNotNull { q -> answers?.answerOf(q)?.let { probability(it[NOUL]) }?.let { q.id to it } }.toMap()
            val choices = choiceQuestions.mapNotNull { q -> answers?.answerOf(q)?.let { choiceOf(it, q) }?.let { q.id to it } }.toMap()
            val complete = scores.size == scoreQuestions.size && choices.size == choiceQuestions.size
            return if (complete) VoiceJudgement.Answered(scores, choices) else null
        }

        private fun JsonObject.answerOf(question: VoiceQuestion): JsonObject? = this[question.id] as? JsonObject

        /** A choice's probability per criterion, or null when any criterion lacks one. */
        private fun choiceOf(answer: JsonObject, question: VoiceQuestion): Map<String, VoiceProbability>? {
            val table = answer[PROBABILITIES] as? JsonObject ?: return null
            val read = question.criteria.mapNotNull { name -> probability(table[name])?.let { name to it } }.toMap()
            return read.takeIf { it.size == question.criteria.distinct().size }
        }

        /** A wire number as a probability, clamped into 0..1; null for a missing, non-numeric or non-finite one. */
        private fun probability(element: JsonElement?): VoiceProbability? {
            val raw = (element as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: return null
            return if (raw.isNaN() || raw.isInfinite()) null else VoiceProbability(raw.coerceIn(0.0, 1.0))
        }
    }
}
