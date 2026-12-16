package com.letta.mobile.data.voice.alba.client

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaJobId
import com.letta.mobile.data.voice.alba.wire.AlbaSidecarUrl
import com.letta.mobile.data.voice.alba.wire.AlbaWire
import com.letta.mobile.data.voice.alba.wire.AutoEndReport
import com.letta.mobile.data.voice.alba.wire.JobResponse
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseOp
import com.letta.mobile.data.voice.alba.wire.LeaseRequest
import com.letta.mobile.data.voice.alba.wire.LeaseResponse
import com.letta.mobile.data.voice.alba.wire.LiveTurnResponse
import com.letta.mobile.data.voice.alba.wire.PartialResponse
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageRid
import com.letta.mobile.data.voice.alba.wire.TtsRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

/**
 * The Alba sidecar over Ktor, on the supplied [engine] (the same way the speech and host voice
 * clients are built): its own isolated client, no redirects, no logging, so nothing it records or
 * throws carries the address, the user's words or audio.
 *
 * Retries follow rules R21 (triage, same request id) and R22 (job polls and speech lines);
 * lease calls, partials, live turns and auto-end reports are single attempts. A 409 is never
 * retried. [pause] is the delay between attempts and is injectable for tests.
 */
class AlbaSidecarClient(
    engine: HttpClientEngine,
    private val baseUrl: AlbaSidecarUrl,
    private val timeouts: AlbaTimeouts = AlbaTimeouts(),
    private val retry: AlbaRetryPolicy = AlbaRetryPolicy(),
    private val pause: suspend (Duration) -> Unit = { delay(it) },
) : AlbaSidecar {
    private val client = HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = timeouts.connect.inWholeMilliseconds
            requestTimeoutMillis = timeouts.request.inWholeMilliseconds
        }
    }
    private val speech = SpeechStreams(retry, pause)

    override suspend fun lease(op: LeaseOp, device: AlbaDeviceId, epoch: LeaseEpoch?): LeaseReply = guarded {
        val response = client.post {
            url(target(AlbaWire.LEASE_PATH))
            setBody(TextContent(LettaJson.wire.encodeToString(LeaseRequest.serializer(), LeaseRequest.of(op, device, epoch)), ContentType.Application.Json))
        }
        val status = response.status.value
        if (status != HTTP_OK && !(op == LeaseOp.RENEW && status == HTTP_CONFLICT)) throw AlbaException(failureFor(status), status)
        LeaseReply(status, decode(LeaseResponse.serializer(), response))
    }

    override suspend fun partial(rid: TriageRid, device: AlbaDeviceId, epoch: LeaseEpoch, pcm: ByteArray, pause: Boolean): PartialResponse =
        guarded {
            val response = client.post {
                url(target(AlbaWire.PARTIAL_PATH))
                parameter(AlbaWire.Query.RID, rid.value)
                parameter(AlbaWire.Query.DEVICE, device.value)
                parameter(AlbaWire.Query.EPOCH, epoch.value)
                if (pause) parameter(AlbaWire.Query.PAUSE, "1")
                setBody(ByteArrayContent(pcm, ContentType.Application.OctetStream))
            }
            checked(response)
            decode(PartialResponse.serializer(), response)
        }

    override suspend fun triage(
        rid: TriageRid,
        device: AlbaDeviceId,
        epoch: LeaseEpoch?,
        wav: ByteArray,
        context: String?,
        takeover: Boolean,
    ): TriageResponse {
        var failure: AlbaException? = null
        var badGateway: TriageResponse? = null
        for (attempt in 1..retry.triageAttempts) {
            when (val outcome = triageAttempt(rid, device, epoch, wav, context, takeover)) {
                is TriageAttempt.Decided -> return outcome.response
                is TriageAttempt.BadGateway -> badGateway = outcome.response
                is TriageAttempt.Failed -> {
                    if (!retryable(outcome.error)) throw outcome.error
                    failure = outcome.error
                }
            }
            if (attempt < retry.triageAttempts) pause(retry.triageStep * attempt)
        }
        return badGateway ?: throw (failure ?: AlbaException(AlbaFailure.UNREACHABLE))
    }

    private suspend fun triageAttempt(
        rid: TriageRid,
        device: AlbaDeviceId,
        epoch: LeaseEpoch?,
        wav: ByteArray,
        context: String?,
        takeover: Boolean,
    ): TriageAttempt = try {
        val response = client.post {
            url(target(AlbaWire.TRIAGE_PATH))
            parameter(AlbaWire.Query.RID, rid.value)
            parameter(AlbaWire.Query.DEVICE, device.value)
            parameter(AlbaWire.Query.TAKEOVER, if (takeover) "1" else "0")
            epoch?.let { parameter(AlbaWire.Query.EPOCH, it.value) }
            setBody(audioForm(wav, "context" to context))
        }
        when (val status = response.status.value) {
            HTTP_OK -> TriageAttempt.Decided(decode(TriageResponse.serializer(), response))
            HTTP_BAD_GATEWAY -> TriageAttempt.BadGateway(decode(TriageResponse.serializer(), response))
            else -> TriageAttempt.Failed(AlbaException(failureFor(status), status))
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: AlbaException) {
        TriageAttempt.Failed(error)
    } catch (error: Exception) {
        TriageAttempt.Failed(AlbaException(classifyTransport(error)))
    }

    override suspend fun job(job: AlbaJobId, wait: Duration): JobResponse {
        var failure: AlbaException? = null
        for (attempt in 1..retry.fetchAttempts) {
            try {
                return guarded { pollJob(job, wait) }
            } catch (error: AlbaException) {
                if (!retryable(error)) throw error
                failure = error
            }
            if (attempt < retry.fetchAttempts) pause(retry.fetchStep * attempt)
        }
        throw failure ?: AlbaException(AlbaFailure.UNREACHABLE)
    }

    private suspend fun pollJob(job: AlbaJobId, wait: Duration): JobResponse {
        val response = client.get {
            url(target("${AlbaWire.JOB_PATH}/${job.value}"))
            parameter(AlbaWire.Query.WAIT, wait.inWholeSeconds.coerceIn(0, AlbaWire.MAX_JOB_WAIT_SECONDS.toLong()))
            timeout { requestTimeoutMillis = timeouts.longPoll.inWholeMilliseconds }
        }
        return when (val status = response.status.value) {
            HTTP_OK, HTTP_NOT_FOUND -> decode(JobResponse.serializer(), response)
            else -> throw AlbaException(failureFor(status), status)
        }
    }

    override fun jobSpeech(job: AlbaJobId, device: AlbaDeviceId, epoch: LeaseEpoch): Flow<AlbaSpeechPart> = speech.stream {
        client.prepareGet {
            url(target("${AlbaWire.JOB_PATH}/${job.value}/speech"))
            parameter(AlbaWire.Query.DEVICE, device.value)
            parameter(AlbaWire.Query.EPOCH, epoch.value)
            streamTimeouts(timeouts.streamIdle)
        }
    }

    override fun tts(text: String, device: AlbaDeviceId?, epoch: LeaseEpoch?): Flow<AlbaSpeechPart> = speech.stream {
        val body = LettaJson.wire.encodeToString(TtsRequest.serializer(), TtsRequest(text, device, epoch))
        client.preparePost {
            url(target(AlbaWire.TTS_PATH))
            setBody(TextContent(body, ContentType.Application.Json))
            streamTimeouts(timeouts.streamIdle)
        }
    }

    override suspend fun liveTurn(device: AlbaDeviceId, epoch: LeaseEpoch, wav: ByteArray, assistantLast: String): LiveTurnResponse =
        guarded {
            val response = client.post {
                url(target(AlbaWire.LIVE_TURN_PATH))
                parameter(AlbaWire.Query.DEVICE, device.value)
                parameter(AlbaWire.Query.EPOCH, epoch.value)
                setBody(audioForm(wav, "assistant_last" to assistantLast))
            }
            checked(response)
            decode(LiveTurnResponse.serializer(), response)
        }

    override suspend fun autoEnd(report: AutoEndReport) {
        guarded {
            val response = client.post {
                url(target(AlbaWire.AUTO_END_PATH))
                setBody(TextContent(LettaJson.wire.encodeToString(AutoEndReport.serializer(), report), ContentType.Application.Json))
            }
            checked(response)
        }
    }

    /** Cancels the requests in flight and closes the client. */
    fun close() {
        client.coroutineContext.cancel()
        client.close()
    }

    private fun target(path: String): Url {
        val base = Url(baseUrl.value)
        val segments = base.segments.filter { it.isNotEmpty() } + path.split('/').filter { it.isNotEmpty() }
        return URLBuilder(base).apply { pathSegments = segments }.build()
    }

    private fun audioForm(wav: ByteArray, extra: Pair<String, String?>): MultiPartFormDataContent = MultiPartFormDataContent(
        formData {
            append(
                "audio",
                wav,
                Headers.build {
                    append(HttpHeaders.ContentType, "audio/wav")
                    append(HttpHeaders.ContentDisposition, "filename=\"u.wav\"")
                },
            )
            extra.second?.let { append(extra.first, it) }
        },
    )

    private fun checked(response: HttpResponse) {
        val status = response.status.value
        if (status != HTTP_OK) throw AlbaException(failureFor(status), status)
    }

    private suspend fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, response: HttpResponse): T =
        runCatching { LettaJson.wire.decodeFromString(serializer, response.bodyAsText()) }
            .getOrElse { error ->
                if (error is CancellationException) throw error
                throw AlbaException(AlbaFailure.BAD_RESPONSE, response.status.value)
            }

    private suspend fun <T> guarded(block: suspend () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: AlbaException) {
        throw error
    } catch (error: Exception) {
        throw AlbaException(classifyTransport(error))
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_CONFLICT = 409
        const val HTTP_NOT_FOUND = 404
        const val HTTP_BAD_GATEWAY = 502
    }
}

/** One triage attempt's outcome, so the retry loop can tell a decision from a failure. */
private sealed interface TriageAttempt {
    /** HTTP 200: a decision (possibly `busy` or `ignore`). */
    data class Decided(val response: TriageResponse) : TriageAttempt

    /** HTTP 502: the server's error body; the request id may be retried. */
    data class BadGateway(val response: TriageResponse) : TriageAttempt

    /** No usable answer. */
    data class Failed(val error: AlbaException) : TriageAttempt
}
