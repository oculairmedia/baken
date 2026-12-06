package com.letta.mobile.data.controller.node.iroh.voice.v2.sidecar

import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceUpstreamFailure
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceUpstreamWire
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.pcm.VoiceAudioException
import com.letta.mobile.data.voice.audio.pcm.WavStreamDecoder
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionOutcome
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.utils.io.readAvailable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The secret that authorises the host's calls to the sidecar's internal routes; read per call, never logged. */
internal fun interface SidecarToken {
    /** The token, or null when none is configured. */
    fun read(): String?
}

/** The budgets of calls to the sidecar. */
internal data class SidecarTimeouts(
    val connect: Duration = 3.seconds,
    val triage: Duration = 20.seconds,
    val lookup: Duration = 45.seconds,
    val speech: Duration = 120.seconds,
    val firstByte: Duration = 20.seconds,
)

/**
 * [VoiceSidecar] over the sidecar's HTTP API (`/hf/triage`, `/hf/caller/lookup`, `/hf/tts`) on a Ktor [engine]:
 * an isolated client with no logging and no redirects.
 *
 * The sidecar keeps a demo-era lease per device; the host is the authority for the active device, so every
 * triage here claims the sidecar's lease as one fixed host-side id with `takeover=1` and the page's fencing is
 * never involved. Lookups go to the internal route with [token]. No response body is passed on or logged, only
 * the fields read here, mapped from raw wire strings to closed types at this boundary.
 */
internal class KtorVoiceSidecar(
    engine: HttpClientEngine,
    private val baseUrl: String,
    private val token: SidecarToken = SidecarToken { null },
    private val timeouts: SidecarTimeouts = SidecarTimeouts(),
) : VoiceSidecar {
    private val client = HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = timeouts.connect.inWholeMilliseconds
            socketTimeoutMillis = timeouts.firstByte.inWholeMilliseconds
        }
    }

    override suspend fun triage(clip: SidecarClip, context: String?): SidecarTriage = guarded(timeouts.triage) {
        val response = client.post("${base()}$TRIAGE_PATH") {
            parameter("device", HOST_DEVICE)
            parameter("takeover", "1")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("audio", clip.wav, WAV_PART)
                        context?.let { append("context", it) }
                    },
                ),
            )
        }
        requireOk(response)
        val wire = decode(TriageWire.serializer(), response.bodyAsText())
        SidecarWire.triage(wire)
    }

    override suspend fun lookup(query: String, context: SidecarLookupContext): SidecarLookup = guarded(timeouts.lookup) {
        val secret = token.read() ?: throw VoiceV2Refusal(HostVoiceErrorCode.NOT_CONFIGURED)
        val response = client.post("${base()}$LOOKUP_PATH") {
            header(INTERNAL_HEADER, secret)
            setBody(TextContent(SidecarWire.lookupBody(query, context).toString(), ContentType.Application.Json))
        }
        requireOk(response)
        SidecarWire.lookup(decode(LookupWire.serializer(), response.bodyAsText()))
    }

    override fun speak(text: String): Flow<PcmChunk> = channelFlow {
        val decoder = WavStreamDecoder()
        val sent = Channel<Unit>(Channel.CONFLATED)
        launch {
            if (withTimeoutOrNull(timeouts.firstByte.inWholeMilliseconds) { sent.receive() } == null) {
                throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_TIMEOUT)
            }
        }
        guarded(timeouts.speech) {
            client.preparePost("${base()}$TTS_PATH") {
                setBody(TextContent(buildJsonObject { put("text", text) }.toString(), ContentType.Application.Json))
            }.execute { response ->
                sent.trySend(Unit)
                requireOk(response)
                val body = response.bodyAsChannel()
                val buffer = ByteArray(CHUNK_BYTES)
                var read = body.readAvailable(buffer, 0, buffer.size)
                while (read >= 0) {
                    if (read > 0) decodeChunk(decoder, buffer.copyOf(read))?.let { send(it) }
                    read = body.readAvailable(buffer, 0, buffer.size)
                }
                if (!decoder.complete) throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE)
            }
        }
    }

    /** The PCM [bytes] completes, or a bad response when the stream is not a WAVE the decoder reads. */
    private fun decodeChunk(decoder: WavStreamDecoder, bytes: ByteArray): PcmChunk? = try {
        decoder.push(bytes)
    } catch (expectedRefusal: VoiceAudioException) {
        throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE)
    }

    /** Releases the HTTP client. */
    fun close() {
        client.close()
    }

    private fun base(): String = baseUrl.trimEnd('/')

    private fun requireOk(response: HttpResponse) {
        val status = response.status.value
        val code = when {
            status in OK_FIRST..OK_LAST -> return
            status == CONFLICT -> HostVoiceErrorCode.BUSY
            status == FORBIDDEN || status == UNAUTHORIZED -> HostVoiceErrorCode.UPSTREAM_UNAUTHORIZED
            status == REQUEST_TIMEOUT || status == GATEWAY_TIMEOUT -> HostVoiceErrorCode.UPSTREAM_TIMEOUT
            status == BAD_GATEWAY || status == SERVICE_UNAVAILABLE -> HostVoiceErrorCode.UPSTREAM_UNREACHABLE
            status in CLIENT_FIRST..CLIENT_LAST -> HostVoiceErrorCode.UPSTREAM_REJECTED
            else -> HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE
        }
        throw VoiceV2Refusal(code)
    }

    private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T =
        runCatching { LettaJson.wire.decodeFromString(serializer, body) }
            .getOrElse { throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE) }

    /** Runs [block] within [budget], mapping every failure to the closed set; a refusal and cancellation pass through. */
    private suspend fun <T> guarded(budget: Duration, block: suspend () -> T): T {
        val answer = try {
            withTimeoutOrNull(budget) { Held(block()) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (expectedFailure: Exception) {
            throw refusalFor(expectedFailure)
        }
        return (answer ?: timedOut()).value
    }

    /** The budget ran out before the upstream answered. */
    private fun timedOut(): Nothing = throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_TIMEOUT)

    /** What [failure] is on the wire: itself when it is a refusal or a cancellation, else the classified upstream code. */
    private fun refusalFor(failure: Exception): Exception = when (failure) {
        is CancellationException, is VoiceV2Refusal -> failure
        else -> {
            val classified = VoiceUpstreamWire.classify(failure) as? VoiceUpstreamFailure
            VoiceV2Refusal(classified?.code ?: HostVoiceErrorCode.UPSTREAM_UNREACHABLE)
        }
    }

    private class Held<T>(val value: T)

    private companion object {
        const val TRIAGE_PATH = "/hf/triage"
        const val LOOKUP_PATH = "/hf/caller/lookup"
        const val TTS_PATH = "/hf/tts"
        const val INTERNAL_HEADER = "X-Alba-Internal"

        /** The fixed id the host claims the sidecar's per-device lease with; the host, not the sidecar, arbitrates devices. */
        const val HOST_DEVICE = "baken-host"
        const val WAV_MIME = "audio/wav"
        val WAV_PART: Headers = Headers.build {
            append(HttpHeaders.ContentType, WAV_MIME)
            append(HttpHeaders.ContentDisposition, "filename=\"u.wav\"")
        }
        const val CHUNK_BYTES = 8 * 1024
        const val OK_FIRST = 200
        const val OK_LAST = 299
        const val CLIENT_FIRST = 400
        const val CLIENT_LAST = 499
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val REQUEST_TIMEOUT = 408
        const val CONFLICT = 409
        const val BAD_GATEWAY = 502
        const val SERVICE_UNAVAILABLE = 503
        const val GATEWAY_TIMEOUT = 504
    }
}

/** The sidecar's `/hf/triage` answer, raw wire strings; mapped to closed types by [SidecarWire]. */
@Serializable
internal data class TriageWire(
    @SerialName("route") val route: String? = null,
    @SerialName("why") val why: String? = null,
    @SerialName("transcript") val transcript: String = "",
)

/** The sidecar's `/hf/caller/lookup` answer, raw. */
@Serializable
internal data class LookupWire(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("answer") val answer: String = "",
    @SerialName("evidence") val evidence: List<JsonObject> = emptyList(),
    @SerialName("refused") val refused: JsonPrimitive? = null,
)

/** The mapping between the sidecar's raw wire strings and the host's closed types; the only place those strings are read. */
internal object SidecarWire {
    /**
     * The triage the sidecar answered, as the contract's outcome: `ignore` is ignored, `escalate` a call, `direct` the grounded
     * lookup when the sidecar said it needs one and a plain answer otherwise. Its own `busy` is `voice.busy`; any other route is
     * not a triage.
     */
    fun triage(wire: TriageWire): SidecarTriage {
        val outcome = when (wire.route) {
            "ignore" -> VoiceDecisionOutcome.Ignore
            "direct" -> if (wire.why == LOOKUP) VoiceDecisionOutcome.Lookup() else VoiceDecisionOutcome.Answer
            "escalate" -> VoiceDecisionOutcome.Escalate()
            "busy" -> throw VoiceV2Refusal(HostVoiceErrorCode.BUSY)
            else -> throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE)
        }
        return SidecarTriage(wire.transcript, outcome)
    }

    /** The lookup answer: grounded text, or [SidecarLookup.Refused] when the sidecar gave none or refused. */
    fun lookup(wire: LookupWire): SidecarLookup =
        if (wire.ok && wire.answer.isNotBlank()) SidecarLookup.Answer(wire.answer, wire.evidence.size) else SidecarLookup.Refused

    /** The lookup request body. */
    fun lookupBody(query: String, context: SidecarLookupContext): JsonObject = buildJsonObject {
        put("query", query.take(MAX_QUERY))
        putJsonObject("context") {
            val turns = context.recentUserTurns.takeLast(MAX_TURNS)
            put("recent_user_turns", buildJsonArray { turns.forEach { add(JsonPrimitive(it.take(MAX_LINE))) } })
            context.assistantLastLine?.let { put("assistant_last_line", it.take(MAX_LINE)) }
        }
    }

    private const val LOOKUP = "lookup"
    private const val MAX_QUERY = 500
    private const val MAX_TURNS = 4
    private const val MAX_LINE = 300
}
