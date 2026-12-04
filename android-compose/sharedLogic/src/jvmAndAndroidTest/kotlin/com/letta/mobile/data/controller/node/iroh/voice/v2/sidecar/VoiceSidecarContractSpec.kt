package com.letta.mobile.data.controller.node.iroh.voice.v2.sidecar

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.TriageReason
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.TriageRoute
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.pcm.PcmAudio
import com.letta.mobile.data.voice.audio.pcm.WavCodec
import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList

/** What the engine behind a sidecar will answer next; set by the law, applied by the subject. */
internal class SidecarScript {
    /** The route triage answers with. */
    var route: TriageRoute = TriageRoute.DIRECT

    /** The reason it gives. */
    var reason: TriageReason? = TriageReason.LOOKUP

    /** The words it heard. */
    var transcript: String = "what is the weather tomorrow"

    /** The lookup answer text; null is a refusal to answer. */
    var lookupAnswer: String? = "It will be mild and sunny."

    /** How many samples the speech has. */
    var speechSamples: Int = SPEECH_SAMPLES

    /** When set, every call fails with this code. */
    var failure: HostVoiceV2ErrorCode? = null
}

private const val SPEECH_SAMPLES = 24_000

/** A sidecar under test, with the script that drives its engine. */
internal class SidecarUnderTest(
    /** The sidecar. */
    val sidecar: VoiceSidecar,
    /** What its engine answers. */
    val script: SidecarScript,
)

/** The subject of [VoiceSidecarContractSpec]. */
internal fun sidecarSubject(name: String, build: (SidecarScript) -> VoiceSidecar): ContractSubject<SidecarUnderTest> =
    ContractSubject(name = name, create = { SidecarScript().let { SidecarUnderTest(build(it), it) } })

private val CLIP = SidecarClip(ByteArray(64))

/** Failures that are a whole answer the engine gives; the closed set a caller may see from an upstream. */
private val UPSTREAM_FAILURES = listOf(
    HostVoiceV2ErrorCode.BUSY,
    HostVoiceV2ErrorCode.UPSTREAM_UNAUTHORIZED,
    HostVoiceV2ErrorCode.UPSTREAM_REJECTED,
    HostVoiceV2ErrorCode.UPSTREAM_TIMEOUT,
    HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE,
    HostVoiceV2ErrorCode.UPSTREAM_BAD_RESPONSE,
)

/**
 * The laws every [VoiceSidecar] satisfies: triage reports the words and the route the engine chose, a lookup is a grounded
 * answer or a refusal and never an invented one, speech arrives as PCM whose length is what the engine generated and
 * stops when the collector does, and every failure is one code of the closed set with no words in it.
 */
internal abstract class VoiceSidecarContractSpec(
    subject: ContractSubject<SidecarUnderTest>,
) : ContractSpec<SidecarUnderTest>(subject, { sidecarLaws() })

private suspend fun SidecarUnderTest.samples(): Int = sidecar.speak("hello").toList().sumOf { it.samples.size }

private fun ContractScope<SidecarUnderTest>.sidecarLaws() {
    law("triage reports the route and the words heard") {
        TriageRoute.entries.forEach { route ->
            script.route = route
            val triage = sidecar.triage(CLIP)
            triage.route shouldBe route
            triage.transcript shouldBe script.transcript
        }
    }
    law("triage reports why the engine chose the route, when it said") {
        script.reason = TriageReason.NEEDS_DIALOGUE
        sidecar.triage(CLIP).reason shouldBe TriageReason.NEEDS_DIALOGUE
    }
    law("a lookup is the engine's grounded answer") {
        val answer = sidecar.lookup("weather tomorrow").shouldBeInstanceOf<SidecarLookup.Answer>()
        answer.text shouldBe script.lookupAnswer
    }
    law("a lookup the engine will not ground is a refusal, never an invented answer") {
        script.lookupAnswer = null
        sidecar.lookup("who won last night") shouldBe SidecarLookup.Refused
    }
    law("speech arrives as PCM whose length is what was generated") {
        script.speechSamples = SPEECH_SAMPLES
        samples() shouldBe SPEECH_SAMPLES
    }
    law("collecting the first chunk and stopping is allowed") {
        sidecar.speak("hello").first().samples.isNotEmpty() shouldBe true
    }
    law("every upstream failure of triage is its one closed code") {
        UPSTREAM_FAILURES.forEach { code ->
            script.failure = code
            shouldThrow<VoiceV2Refusal> { sidecar.triage(CLIP) }.code shouldBe code
        }
    }
    law("every upstream failure of a lookup is its one closed code") {
        UPSTREAM_FAILURES.forEach { code ->
            script.failure = code
            shouldThrow<VoiceV2Refusal> { sidecar.lookup("weather") }.code shouldBe code
        }
    }
    law("every upstream failure of speech is its one closed code") {
        UPSTREAM_FAILURES.forEach { code ->
            script.failure = code
            shouldThrow<VoiceV2Refusal> { sidecar.speak("hello").toList() }.code shouldBe code
        }
    }
    law("a failure carries no words") {
        script.failure = HostVoiceV2ErrorCode.UPSTREAM_REJECTED
        val failure = shouldThrow<VoiceV2Refusal> { sidecar.lookup("a very private question") }
        failure.message.orEmpty() shouldNotContain "private"
        CLIP.toString() shouldNotContain "private"
    }
}

/** The fake: answers the script directly, with no HTTP. */
internal class FakeVoiceSidecar(private val script: SidecarScript) : VoiceSidecar {
    private fun checkFailure() {
        script.failure?.let { throw VoiceV2Refusal(it) }
    }

    override suspend fun triage(clip: SidecarClip, context: String?): SidecarTriage {
        checkFailure()
        return SidecarTriage(script.transcript, script.route, script.reason)
    }

    override suspend fun lookup(query: String, context: SidecarLookupContext): SidecarLookup {
        checkFailure()
        return script.lookupAnswer?.let { SidecarLookup.Answer(it, evidenceCount = 1) } ?: SidecarLookup.Refused
    }

    override fun speak(text: String): Flow<PcmChunk> = flow {
        checkFailure()
        val format = PcmFormat(sampleRateHz = RATE, channels = 1)
        var left = script.speechSamples
        while (left > 0) {
            val n = minOf(left, CHUNK)
            emit(PcmChunk(ShortArray(n) { 1 }, format))
            left -= n
        }
    }

    private companion object {
        const val RATE = 24_000
        const val CHUNK = 4_000
    }
}

/** The fake: the first subject. */
internal class FakeVoiceSidecarContractSpec : VoiceSidecarContractSpec(
    sidecarSubject("FakeVoiceSidecar") { FakeVoiceSidecar(it) },
)

private fun wav(samples: Int): ByteArray = WavCodec.encode(PcmAudio(ShortArray(samples) { 1 }, PcmFormat(sampleRateHz = 24_000, channels = 1)))

/** The sidecar's real HTTP shapes, answered from [script] by a Ktor mock. */
internal fun mockSidecarEngine(script: SidecarScript): MockEngine = MockEngine { request ->
    val json = headersOf(HttpHeaders.ContentType, "application/json")
    script.failure?.let { code ->
        return@MockEngine when (code) {
            HostVoiceV2ErrorCode.BUSY -> respond("{}", HttpStatusCode.Conflict)
            HostVoiceV2ErrorCode.UPSTREAM_UNAUTHORIZED -> respond("{}", HttpStatusCode.Forbidden)
            HostVoiceV2ErrorCode.UPSTREAM_REJECTED -> respond("{}", HttpStatusCode.BadRequest)
            HostVoiceV2ErrorCode.UPSTREAM_TIMEOUT -> respond("{}", HttpStatusCode.GatewayTimeout)
            HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE -> respond("{}", HttpStatusCode.ServiceUnavailable)
            else -> respond("this is not what the sidecar says", HttpStatusCode.OK, json)
        }
    }
    when (request.url.encodedPath) {
        "/hf/triage" -> respond(
            """{"route":"${script.route.name.lowercase()}","why":"${wireReason(script.reason)}","transcript":"${script.transcript}"}""",
            HttpStatusCode.OK, json,
        )
        "/hf/caller/lookup" -> respond(
            script.lookupAnswer?.let { """{"ok":true,"answer":"$it","evidence":[{"url":"x"}]}""" } ?: """{"ok":false,"refused":"no_evidence"}""",
            HttpStatusCode.OK, json,
        )
        "/hf/tts" -> respond(wav(script.speechSamples), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/wav"))
        else -> respond("{}", HttpStatusCode.NotFound)
    }
}

private fun wireReason(reason: TriageReason?): String = when (reason) {
    TriageReason.NOT_ADDRESSED -> "not_addressed"
    TriageReason.NEEDS_DIALOGUE -> "needs_dialogue"
    TriageReason.LOOKUP -> "lookup"
    TriageReason.AGENT_QUESTION -> "self_contained_question"
    TriageReason.SMALL_TALK -> "small_talk"
    null -> ""
}

/** The real adapter over a mock of the sidecar's HTTP API. */
internal class KtorVoiceSidecarContractSpec : VoiceSidecarContractSpec(
    sidecarSubject("KtorVoiceSidecar(mock sidecar)") { script ->
        KtorVoiceSidecar(mockSidecarEngine(script), "http://sidecar.invalid:18990", SidecarToken { "internal-token" })
    },
)

/** What only the HTTP adapter does: the wire boundary. */
internal class KtorVoiceSidecarTest : io.kotest.core.spec.style.FunSpec({
    test("an unknown route string is a bad response, not a guess") {
        val engine = MockEngine { respond("""{"route":"teleport","transcript":"x"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        shouldThrow<VoiceV2Refusal> { KtorVoiceSidecar(engine, "http://s.invalid").triage(CLIP) }.code shouldBe HostVoiceV2ErrorCode.UPSTREAM_BAD_RESPONSE
    }
    test("the sidecar's own busy route is voice.busy") {
        val engine = MockEngine { respond("""{"route":"busy","why":"standby"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        shouldThrow<VoiceV2Refusal> { KtorVoiceSidecar(engine, "http://s.invalid").triage(CLIP) }.code shouldBe HostVoiceV2ErrorCode.BUSY
    }
    test("a lookup with no internal token configured is voice.not_configured and sends nothing") {
        var sent = false
        val engine = MockEngine { sent = true; respond("{}", HttpStatusCode.OK) }
        shouldThrow<VoiceV2Refusal> { KtorVoiceSidecar(engine, "http://s.invalid").lookup("q") }.code shouldBe HostVoiceV2ErrorCode.NOT_CONFIGURED
        sent shouldBe false
    }
    test("a lookup sends the token only in its header and a triage claims the lease as the host with takeover") {
        val seen = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val engine = MockEngine { request ->
            seen += request
            respond(
                if (request.url.encodedPath == "/hf/triage") """{"route":"ignore","transcript":""}""" else """{"ok":true,"answer":"a"}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val sidecar = KtorVoiceSidecar(engine, "http://s.invalid", SidecarToken { "internal-token" })
        sidecar.triage(CLIP)
        sidecar.lookup("q")
        seen[0].url.parameters["device"] shouldBe "baken-host"
        seen[0].url.parameters["takeover"] shouldBe "1"
        seen[0].headers["X-Alba-Internal"] shouldBe null
        seen[1].headers["X-Alba-Internal"] shouldBe "internal-token"
        seen[1].url.toString() shouldNotContain "internal-token"
    }
    test("speech that is cut off before its declared length is a bad response") {
        val whole = wav(SPEECH_SAMPLES)
        val engine = MockEngine { respond(whole.copyOf(whole.size - 100), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/wav")) }
        shouldThrow<VoiceV2Refusal> { KtorVoiceSidecar(engine, "http://s.invalid").speak("x").toList() }.code shouldBe HostVoiceV2ErrorCode.UPSTREAM_BAD_RESPONSE
    }
})
