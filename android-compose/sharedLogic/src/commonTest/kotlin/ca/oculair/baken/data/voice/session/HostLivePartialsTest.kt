package ca.oculair.baken.data.voice.session

import ca.oculair.baken.data.voice.session.listening.ServerFirstRecognizer
import ca.oculair.baken.data.voice.local.PreparedRecognizer
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.pipeline.HostSimulator
import ca.oculair.baken.data.voice.pipeline.factory.HostTriageEngineFactory
import ca.oculair.baken.data.voice.pipeline.factory.HostTurnAccess
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.SpeechLanguage
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioClip
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.consent.EndpointOrigin
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrant
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import ca.oculair.baken.data.voice.consent.VoiceEndpointPayload
import ca.oculair.baken.data.voice.endpoint.SpeechTranscript
import ca.oculair.baken.data.voice.endpoint.TranscriptionPurpose
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.host.HostSpeechSetup
import ca.oculair.baken.data.voice.host.HostTranscriptionSetup
import ca.oculair.baken.data.voice.host.HostVoiceConnectionCandidate
import ca.oculair.baken.data.voice.host.HostVoiceEndpoint
import ca.oculair.baken.data.voice.host.HostVoiceModels
import ca.oculair.baken.data.voice.host.HostVoiceSetupCommand
import ca.oculair.baken.data.voice.host.HostVoiceSetupStatus
import ca.oculair.baken.data.voice.host.HostVoiceTestResult
import ca.oculair.baken.data.voice.host.HostVoiceWire
import ca.oculair.baken.data.voice.host.SpeechContext
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.SentUtterance
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.responder.VoiceChatState
import ca.oculair.baken.data.voice.vad.Amplitude
import ca.oculair.baken.data.voice.vad.VadSignals
import ca.oculair.baken.data.voice.vad.ear.ScriptedSource
import io.ktor.client.engine.mock.MockEngine
import ca.oculair.baken.data.voice.host.HostVoiceReachability
import ca.oculair.baken.data.voice.host.HostVoiceReachabilityState
import ca.oculair.baken.data.voice.host.HostVoiceException
import ca.oculair.baken.data.voice.host.HostVoiceErrorCode
import ca.oculair.baken.data.voice.local.FakeLocalRecognizer
import ca.oculair.baken.data.voice.local.LocalHandoverReason
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The person's words live on a client without its own recogniser (the desktop): its server ear
 * reports partial transcripts when the shared speech server the host names is on the person's own
 * network, a Tailscale name included, and stays quiet for a server out on the internet.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HostLivePartialsTest {
    private val signals = VadSignals()

    @Test
    fun aSharedServerOnTheTailnetShowsTheWordsLive() = runTest {
        val endpoint = Endpoint()
        val events = listenOnce("https://speech.example-tailnet.ts.net:8443", endpoint)
        val partials = events.filterIsInstance<VoiceEarEvent.PartialTranscript>()
        assertTrue(partials.isNotEmpty(), "live words while the person speaks")
        assertEquals("hello there", (events.last() as VoiceEarEvent.EndOfTurn).utterance.text.value)
        assertTrue(TranscriptionPurpose.LIVE_PARTIAL in endpoint.purposes, "interval partials reach the host as live partials")
        assertEquals(TranscriptionPurpose.TURN, endpoint.purposes.last(), "the whole turn reaches the host as a turn")
    }

    @Test
    fun aSharedServerOnTheInternetSendsNoPartials() = runTest {
        val endpoint = Endpoint()
        val events = listenOnce("https://speech.example.invalid", endpoint)
        assertEquals(emptyList(), events.filterIsInstance<VoiceEarEvent.PartialTranscript>())
        assertEquals(listOf(TranscriptionPurpose.TURN), endpoint.purposes, "only the whole turn, as a turn")
        assertEquals("hello there", (events.last() as VoiceEarEvent.EndOfTurn).utterance.text.value)
    }

    @Test
    fun theDefaultFollowsTheServerWhereverItIsReached() {
        val tuning = VoiceTuning()
        val local = listOf("https://speech.example-tailnet.ts.net:8443", "http://100.101.102.103:8880", "http://127.0.0.1:8880")
        val remote = listOf(
            "https://speech.example.invalid",
            "http://100.128.0.1:8880",
            "https://ts.net.example.invalid",
            "https://notts.net",
        )
        local.forEach { assertTrue(tuning.livePartialsFor(SpeechEndpointUrl(it)), it) }
        remote.forEach { assertTrue(!tuning.livePartialsFor(SpeechEndpointUrl(it)), it) }
        assertTrue(!tuning.livePartialsFor(null), "no server, no partials")
        assertTrue(!VoiceTuning(livePartials = false).livePartialsFor(SpeechEndpointUrl(local.first())), "the stored choice wins")
    }

    /** One spoken turn through a session routed to the host's shared server at [server]; every ear event up to its end. */
    private val local = FakeLocalRecognizer()
    private val endpoint = Endpoint()
    private val origin = EndpointOrigin("https://speech.example.invalid")
    private val status = HostVoiceSetupStatus(
        contractVersion = HostVoiceWire.CONTRACT_VERSION,
        configured = true,
        baseUrl = "https://speech.example.invalid",
        transcription = HostTranscriptionSetup(available = true),
        speech = HostSpeechSetup(available = true),
    )

    private class MissingEngine(override val original: ServerFirstRecognizer) :
        PreparedRecognizer, LocalSpeechRecognizer by original {
        override val fellBack = true
        override suspend fun start(loaded: (Long) -> Unit) = false
        override suspend fun prepare(request: LocalRecognitionRequest, output: () -> Boolean, beforePlatformOpen: suspend () -> Unit,
            loaded: (Long) -> Unit) =
            original.open(request)
    }

    @Test fun missingEngineHealthy() = missingEngine(LocalHandoverReason.UNAVAILABLE)
    @Test fun missingEngineOffline() = missingEngine(LocalHandoverReason.SERVER_UNAVAILABLE, offline = true)
    @Test fun missingEngineNoConsent() = missingEngine(LocalHandoverReason.ENGINE_UNAVAILABLE, granted = false)
    @Test fun missingEngineLocal() = missingEngine(LocalHandoverReason.ENGINE_UNAVAILABLE, setting = VoiceListening.LOCAL)

    private fun missingEngine(
        expected: LocalHandoverReason,
        offline: Boolean = false,
        granted: Boolean = true,
        setting: VoiceListening = VoiceListening.AUTOMATIC,
    ) = runTest {
        val host = if (offline) status.copy(transcription = HostTranscriptionSetup()) else status
        val route = VoiceRoute.Host(endpoint, host, origin)
        val grant = VoiceEndpointGrant(origin, VoiceEndpointPayload.AUDIO_FOR_TRANSCRIPTION)
        val grants = VoiceEndpointGrants(if (granted) setOf(grant) else emptySet())
        for (pipeline in listOf(VoicePipeline.CASCADE, VoicePipeline.HOST_TRIAGE)) {
            val windows = FakeLocalRecognizer()
            val audio = Audio(spokenTurn(), MissingEngine(ServerFirstRecognizer(windows)))
            val cascade = EndpointVoiceEngineFactory(audio, { error("direct") })
            val factory = HostTriageEngineFactory(cascade, audio, HostTurnAccess { HostSimulator() })
            val setup = VoiceSetup(listening = setting, pipeline = pipeline)
            val services = VoiceSessionServices.standalone(setup)
            val set = factory.create(VoiceEngineRequest(Session, setup, null, { grants }, backgroundScope, services, route))
            endpoint.purposes.clear()
            val listen = backgroundScope.launch { set.engines.ear.listen().collect {} }
            runCurrent()
            assertEquals(expected, set.handover.value)
            val server = expected == LocalHandoverReason.UNAVAILABLE
            assertEquals(server, windows.sessions.isEmpty())
            assertEquals(server, TranscriptionPurpose.TURN in endpoint.purposes)
            listen.cancel()
            runCurrent()
            set.release()
        }
    }

    private fun TestScope.windows(
        host: HostVoiceSetupStatus = status,
        setting: VoiceListening = VoiceListening.AUTOMATIC,
        granted: Boolean = true,
    ): VoiceEngineSet {
        val audio = Audio(spokenTurn(), ServerFirstRecognizer(local))
        val factory = EndpointVoiceEngineFactory(audio, { error("no direct request") })
        val setup = VoiceSetup(listening = setting)
        val route = VoiceRoute.Host(endpoint, host, origin)
        val grant = VoiceEndpointGrant(origin, VoiceEndpointPayload.AUDIO_FOR_TRANSCRIPTION)
        val grants = VoiceEndpointGrants(if (granted) setOf(grant) else emptySet())
        val request = VoiceEngineRequest(Session, setup, null, { grants }, backgroundScope, VoiceSessionServices.standalone(setup), route)
        assertEquals(setting != VoiceListening.LOCAL, factory.listensOnServer(setup))
        val needsGrant = factory.listensOnServer(setup, route)
        val expected = setting != VoiceListening.LOCAL && host == status
        assertEquals(expected, needsGrant)
        assertEquals(if (expected) VoiceSetupGap.NO_DEVICE_ACK else null, setup.gapFor(route, needsGrant))
        assertEquals(null, setup.copy(hostAudioAck = origin).gapFor(route, needsGrant))
        return factory.create(request)
    }

    @Test
    fun windowsAutomaticUsesHealthyServer() = runTest {
        val set = windows()
        set.engines.ear.listen().first { it is VoiceEarEvent.EndOfTurn }
        assertEquals(listOf(TranscriptionPurpose.TURN), endpoint.purposes)
        assertTrue(local.sessions.isEmpty())
        set.release()
    }

    @Test
    fun windowsAutomaticRequiresAudioGrant() = runTest {
        val set = windows(granted = false)
        set.engines.ear.listen().first { it is VoiceEarEvent.Failed }
        assertTrue(endpoint.purposes.isEmpty())
        assertEquals(null, set.handover.value)
        set.release()
    }

    @Test
    fun windowsOfflineOrWithoutTranscriptionStartsLocal() = runTest {
        val offline = HostVoiceReachability(state = HostVoiceReachabilityState.FAILED, error = HostVoiceErrorCode.UPSTREAM_UNREACHABLE)
        val unavailable = listOf(status.copy(reachability = offline), status.copy(transcription = HostTranscriptionSetup()))
        for (host in unavailable) {
            val set = windows(host)
            val job = backgroundScope.launch { set.engines.ear.listen().collect {} }
            runCurrent()
            assertEquals(LocalHandoverReason.SERVER_UNAVAILABLE, set.handover.value)
            assertTrue(local.sessions.isNotEmpty())
            assertTrue(endpoint.purposes.isEmpty())
            job.cancel()
            runCurrent()
            set.release()
        }
    }

    @Test
    fun windowsExplicitChoiceWins() = runTest {
        val set = windows(setting = VoiceListening.LOCAL)
        val job = backgroundScope.launch { set.engines.ear.listen().collect {} }
        runCurrent()
        assertTrue(local.sessions.isNotEmpty())
        assertTrue(endpoint.purposes.isEmpty())
        job.cancel()
        runCurrent()
        set.release()
        endpoint.offline = true
        val forced = windows(setting = VoiceListening.SERVER)
        forced.engines.ear.listen().first { it is VoiceEarEvent.Failed }
        assertEquals(null, forced.handover.value)
        forced.release()
    }

    @Test
    fun windowsFailedTurnRetainsOneRetryWithLocalListening() = runTest {
        val set = windows()
        val ear = set.engines.ear
        endpoint.offline = true
        val failed = ear.listen().first { it is VoiceEarEvent.Failed } as VoiceEarEvent.Failed
        val handle = checkNotNull(failed.retry)
        assertEquals(LocalHandoverReason.SERVER_UNAVAILABLE, set.handover.value)
        endpoint.offline = false
        val events = mutableListOf<VoiceEarEvent>()
        backgroundScope.launch { ear.listen().collect { events += it } }
        runCurrent()
        assertTrue(local.sessions.isNotEmpty())
        assertTrue(ear.retry(handle))
        assertTrue(!ear.retry(handle))
        runCurrent()
        assertEquals(1, events.filterIsInstance<VoiceEarEvent.EndOfTurn>().size)
        assertEquals(2, endpoint.purposes.size)
        set.release()
    }

    private suspend fun kotlinx.coroutines.test.TestScope.listenOnce(server: String, endpoint: Endpoint): List<VoiceEarEvent> {
        val origin = EndpointOrigin(server)
        val status = HostVoiceSetupStatus(
            contractVersion = HostVoiceWire.CONTRACT_VERSION,
            configured = true,
            baseUrl = server,
            transcription = HostTranscriptionSetup(available = true, model = "whisper-1"),
            speech = HostSpeechSetup(available = true, model = "tts-1", voice = "alloy"),
        )
        val grants = VoiceEndpointGrants(setOf(VoiceEndpointGrant(origin, VoiceEndpointPayload.AUDIO_FOR_TRANSCRIPTION)))
        val route = VoiceRoute.Host(endpoint, status, origin)
        val factory = EndpointVoiceEngineFactory(Audio(spokenTurn()), { MockEngine { error("no direct request") } })
        val services = VoiceSessionServices.standalone(VoiceSetup())
        val request = VoiceEngineRequest(Session, VoiceSetup(), null, { grants }, backgroundScope, services, route)
        val set = factory.create(request)
        val events = mutableListOf<VoiceEarEvent>()
        set.engines.ear.listen().takeWhile { event ->
            events += event
            event !is VoiceEarEvent.EndOfTurn && event !is VoiceEarEvent.Failed
        }.toList()
        set.release()
        return events
    }

    /** A quiet room, two seconds of speech, then the silence that ends the turn, in 512-sample frames. */
    private fun spokenTurn(): List<ShortArray> {
        val audio = signals.noise(1.seconds, VadSignals.BED) + signals.speechLike(2.seconds, Amplitude(8_000)) +
            signals.noise(1500.milliseconds, VadSignals.BED)
        return audio.toList().chunked(FRAME).map { it.toShortArray() }
    }

    private class Audio(private val script: List<ShortArray>, val local: LocalSpeechRecognizer? = null) : VoiceAudio {
        override fun microphone(format: AudioFrameFormat): AudioFrameSource = ScriptedSource(script)

        override fun deviceChanges(): Flow<Unit> = emptyFlow()

        override fun speaker(): AudioPlayer = object : AudioPlayer {
            override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) = chunks.collect { }
        }

        override fun localRecognizer(): LocalSpeechRecognizer? = local
    }

    private object Session : VoiceChatSession {
        override val state: StateFlow<VoiceChatState> = MutableStateFlow(VoiceChatState())

        override suspend fun send(text: VoiceText): SentUtterance = SentUtterance(ClientMessageId("m1"))

        override fun stopRun() = Unit
    }

    /** The host: every transcription, partial or final, hears the same words; each request's purpose is recorded. */
    private class Endpoint : HostVoiceEndpoint {
        var offline = false
        val purposes = mutableListOf<TranscriptionPurpose>()

        override suspend fun status(): HostVoiceSetupStatus = error("unused")

        override suspend fun writeSetup(command: HostVoiceSetupCommand): HostVoiceSetupStatus = error("unused")

        override suspend fun clearSetup(expectedRevision: String?): HostVoiceSetupStatus = error("unused")

        override suspend fun testConnection(candidate: HostVoiceConnectionCandidate?): HostVoiceTestResult = error("unused")

        override suspend fun models(): HostVoiceModels = error("unused")

        override suspend fun transcribe(audio: AudioClip, language: SpeechLanguage?, purpose: TranscriptionPurpose): SpeechTranscript {
            purposes += purpose
            if (offline) throw HostVoiceException(HostVoiceErrorCode.UPSTREAM_UNREACHABLE)
            return SpeechTranscript(VoiceText("hello there"))
        }

        override fun synthesize(text: VoiceText, context: SpeechContext): Flow<PcmChunk> = emptyFlow()
    }

    private companion object {
        const val FRAME = 512
    }
}
