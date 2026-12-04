package com.letta.mobile.data.controller.node.iroh.voice.v2.decision

import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceRefusal
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceTarget
import com.letta.mobile.data.controller.node.iroh.servicecredentials.TypeSafeJevAdapter
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.servicecredentials.ServiceCredentialErrorCode
import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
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
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Where the Jev decision model finds the host's stored TypeSafe credential: its target, or the refusal that says why not. */
internal fun interface JevCredentials {
    /** The stored target. Throws [ServiceRefusal] (`service.not_configured` when no key is stored). */
    suspend fun target(): ServiceTarget
}

/**
 * The default [VoiceDecisionModel]: TypeSafe Jev (`POST /v1/systemone`, typed questions in, one probability per
 * question out), called with the key the host already stores for the `typesafe-jev` service ([credentials]).
 * The key stays on the host: it is read per call, sent only as the Bearer header of this one request to the
 * stored address, and appears in no result, log or error.
 *
 * Unlike the credential test (which sends a fixed synthetic sentence), this sends the person's utterance, and
 * the previous exchange when given, to TypeSafe: that is what a decision is. Nothing is logged or kept.
 *
 * An isolated client: no logging, no redirects. Failures map to the closed v2 set (401/403 unauthorized, 429 and
 * other non-success rejected or timeout, a body without every asked answer a bad response); no response body is
 * passed on, only the probabilities read from it.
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

    override suspend fun ask(input: DecisionInput, questions: Set<DecisionQuestion>): DecisionAnswers {
        require(questions.isNotEmpty()) { "No question asked" }
        val target = try {
            credentials.target()
        } catch (refusal: ServiceRefusal) {
            throw VoiceV2Refusal(
                if (refusal.code == ServiceCredentialErrorCode.NOT_CONFIGURED) HostVoiceV2ErrorCode.NOT_CONFIGURED
                else HostVoiceV2ErrorCode.INTERNAL,
            )
        }
        val body = requestBody(input, questions, target.config[TypeSafeJevAdapter.MODEL_KEY] ?: DEFAULT_MODEL)
        val text = post(target, body)
        return DecisionAnswers(questions.associateWith { question -> read(text, question) })
    }

    override fun toString(): String = "JevVoiceDecisionModel"

    private suspend fun post(target: ServiceTarget, body: JsonObject): String {
        val response = try {
            client.post("${target.baseUrl.trimEnd('/')}$SYSTEM_ONE_PATH") {
                header(HttpHeaders.Authorization, "Bearer ${target.secret}")
                setBody(TextContent(body.toString(), ContentType.Application.Json))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedTimeout: HttpRequestTimeoutException) {
            throw VoiceV2Refusal(HostVoiceV2ErrorCode.UPSTREAM_TIMEOUT)
        } catch (expectedTimeout: ConnectTimeoutException) {
            throw VoiceV2Refusal(HostVoiceV2ErrorCode.UPSTREAM_TIMEOUT)
        } catch (expectedTimeout: SocketTimeoutException) {
            throw VoiceV2Refusal(HostVoiceV2ErrorCode.UPSTREAM_TIMEOUT)
        } catch (expectedFailure: IOException) {
            throw VoiceV2Refusal(HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE)
        }
        refuseUnlessOk(response.status)
        return response.bodyAsText()
    }

    private fun refuseUnlessOk(status: HttpStatusCode) {
        val code = when {
            status == HttpStatusCode.OK -> return
            status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden -> HostVoiceV2ErrorCode.UPSTREAM_UNAUTHORIZED
            status == HttpStatusCode.RequestTimeout || status == HttpStatusCode.GatewayTimeout -> HostVoiceV2ErrorCode.UPSTREAM_TIMEOUT
            status == HttpStatusCode.TooManyRequests || status.value >= SERVER_ERROR_FIRST -> HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE
            status.value in CLIENT_ERROR_FIRST..CLIENT_ERROR_LAST -> HostVoiceV2ErrorCode.UPSTREAM_REJECTED
            else -> HostVoiceV2ErrorCode.UPSTREAM_BAD_RESPONSE
        }
        throw VoiceV2Refusal(code)
    }

    /** The probability the answer to [question] carries, or a bad response when it is absent or not a probability. */
    private fun read(text: String, question: DecisionQuestion): Probability {
        val answers = runCatching { LettaJson.wire.parseToJsonElement(text).jsonObject["answers"]?.jsonObject }.getOrNull()
        val raw = (answers?.get(question.id)?.let { it as? JsonObject }?.get(ANSWER_KEY) as? JsonPrimitive)?.doubleOrNull
        return raw?.let(Probability::clamped) ?: throw VoiceV2Refusal(HostVoiceV2ErrorCode.UPSTREAM_BAD_RESPONSE)
    }

    internal companion object {
        private const val DEFAULT_MODEL = "jev-latest"
        private const val SYSTEM_ONE_PATH = "/v1/systemone"
        private const val ANSWER_KEY = "noul"
        private const val QUESTION_TYPE = "noul"
        private const val CONNECT_TIMEOUT_MS = 3_000L
        private const val REQUEST_TIMEOUT_MS = 6_000L
        private const val CLIENT_ERROR_FIRST = 400
        private const val CLIENT_ERROR_LAST = 499
        private const val SERVER_ERROR_FIRST = 500
        private const val CONTEXT_CHARS = 600

        /** The request body for [questions] about [input]: the state, the model and one typed question per id. */
        internal fun requestBody(input: DecisionInput, questions: Set<DecisionQuestion>, model: String): JsonObject = buildJsonObject {
            putJsonObject("state") {
                put("utterance", input.utterance)
                input.previousExchange?.let { put("previous_exchange", it.takeLast(CONTEXT_CHARS)) }
            }
            put("model", model)
            putJsonObject("questions") {
                questions.forEach { question ->
                    putJsonObject(question.id) {
                        put("type", QUESTION_TYPE)
                        put("instructions", question.instructions)
                        if (question.whenTrue != null && question.whenFalse != null) {
                            putJsonObject("criteria") {
                                put("true", question.whenTrue)
                                put("false", question.whenFalse)
                            }
                        }
                    }
                }
            }
        }
    }
}
