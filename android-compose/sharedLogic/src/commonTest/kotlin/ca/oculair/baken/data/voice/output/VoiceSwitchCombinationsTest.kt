package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.VoiceEndpointSettings
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.SamplePosition
import ca.oculair.baken.data.voice.audio.pcm.PcmAudio
import ca.oculair.baken.data.voice.audio.pcm.WavCodec
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.consent.EndpointOrigin
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrant
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrantSource
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import ca.oculair.baken.data.voice.consent.VoiceEndpointPayload
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.SentUtterance
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.responder.VoiceChatState
import ca.oculair.baken.data.voice.session.EndpointVoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceEngineRequest
import ca.oculair.baken.data.voice.session.VoiceEngineSet
import ca.oculair.baken.data.voice.session.VoiceSessionServices
import ca.oculair.baken.data.voice.session.VoiceSetup
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetry
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

/** The person's microphone as the platform hands it over: it opens only when collected, and counts every opening. */
private class CountingMic : AudioFrameSource {
    override val format = AudioFrameFormat()
    override val echoCancelled = true
    val opens = MutableStateFlow(0)
    val closes = MutableStateFlow(0)
    private val input = Channel<AudioFrame>(Channel.UNLIMITED)

    override fun frames(): Flow<AudioFrame> = flow {
        opens.value += 1
        try {
            emitAll(input.receiveAsFlow())
        } finally {
            closes.value += 1
        }
    }

    /** [count] frames of speech for the voice-activity detector to hear. */
    fun speak(count: Int) {
        repeat(count) { index ->
            val pcm = ShortArray(512) { (8000 * sin((index * 512 + it) * 0.12)).toInt().toShort() }
            input.trySend(AudioFrame(pcm, SamplePosition((index * 512).toLong())))
        }
    }
}

/** The chat the engines answer for: it records what reaches the conversation. */
private class ChatStub : VoiceChatSession {
    override val state: StateFlow<VoiceChatState> = MutableStateFlow(VoiceChatState())
    val sent = mutableListOf<VoiceText>()

    override suspend fun send(text: VoiceText): SentUtterance {
        sent += text
        return SentUtterance(ClientMessageId("m${sent.size}"))
    }

    override fun stopRun() = Unit
}

/** A speaker that would play anything it is given, and remembers that it did. */
private class CountingPlayer : AudioPlayer {
    val streams = mutableListOf<Int>()

    override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) {
        chunks.collect { streams += it.samples.size }
    }
}

/** Exercise the controller's gated engines with fake audio devices and a mock speech endpoint. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSwitchCombinationsTest {
    private val mic = CountingMic()
    private val player = CountingPlayer()
    private val requests = mutableListOf<String>()
    private val synthesis: Int get() = requests.count { it.contains("audio/speech") }

    private fun controls(microphoneOff: Boolean, readAloud: Boolean): VoiceSessionControls {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        store.switches.microphoneTurned(microphoneOff)
        store.switches.readAloudTurned(readAloud)
        return VoiceSessionControls(
            TestTimeSource(),
            MutableStateFlow(SpeechSpeed.Normal),
            saveSpeed = {},
            storedMicrophoneOff = store.switches.microphoneOff,
            saveMicrophoneOff = store.switches::microphoneTurned,
            storedReadAloudOff = !store.switches.readAloud,
            saveReadAloudOff = { muted -> store.switches.readAloudTurned(!muted) },
        )
    }

    private fun TestScope.session(controls: VoiceSessionControls): VoiceEngineSet {
        val audio = object : VoiceAudio {
            override fun microphone(format: AudioFrameFormat): AudioFrameSource = mic
            override fun deviceChanges(): Flow<Unit> = emptyFlow()
            override fun speaker(): AudioPlayer = player
        }
        val wav = WavCodec.encode(PcmAudio(ShortArray(2_400) { 1_000 }, PcmFormat(24_000)))
        val engine = MockEngine { request ->
            requests += request.url.encodedPath
            respond(wav)
        }
        val factory = EndpointVoiceEngineFactory(audio, { engine })
        val url = SpeechEndpointUrl("https://speech.test")
        // Allow both payloads so missing consent cannot mask a broken mute switch.
        val origin = requireNotNull(EndpointOrigin.of(url))
        val allowed = VoiceEndpointPayload.entries.map { VoiceEndpointGrant(origin, it) }.toSet()
        val setup = VoiceSetup(endpoint = VoiceEndpointSettings(url), grants = VoiceEndpointGrants(allowed))
        val grants = VoiceEndpointGrantSource { setup.grants }
        val services = VoiceSessionServices(VoiceTelemetry(), controls)
        // Ktor runs mock requests on a real dispatcher. Keep its timeouts on the same clock.
        val workers = backgroundScope + Dispatchers.Default
        return factory.create(VoiceEngineRequest(ChatStub(), setup, null, grants, workers, services))
    }

    private fun exercise(microphoneOff: Boolean, readAloud: Boolean, check: suspend Session.() -> Unit) = runTest {
        val controls = controls(microphoneOff, readAloud)
        val set = session(controls)
        val session = Session(this, controls, set)
        try {
            session.check()
        } finally {
            session.hearing.cancelAndJoin()
            set.release()
        }
    }

    private inner class Session(val scope: TestScope, val controls: VoiceSessionControls, set: VoiceEngineSet) {
        private val gated = controls.engines(set.engines.ear, set.engines.mouth)
        private val events = Channel<VoiceEarEvent>(Channel.UNLIMITED)
        val hearing = scope.backgroundScope.launch(start = CoroutineStart.LAZY) {
            gated.first.listen().collect { events.send(it) }
        }

        suspend fun awaitMuted() {
            hearing.start()
            assertEquals(VoiceEarEvent.InputLevel(AudioLevel.Silent), events.receive())
            assertEquals(0, mic.opens.value)
        }

        suspend fun awaitListening(openings: Int = 1) {
            hearing.start()
            mic.speak(4)
            events.receiveAsFlow().first { it == VoiceEarEvent.ListeningStarted }
            assertEquals(openings, mic.opens.value)
        }

        suspend fun say() {
            val mouth = gated.second
            val end = scope.async {
                mouth.events.first { it is VoiceMouthEvent.Finished || it is VoiceMouthEvent.Failed }
            }
            scope.runCurrent()
            val id = SpeechSegmentId(1)
            mouth.speak(SpeechSegment(id, VoiceText("The report is ready.")))
            mouth.flush()
            assertEquals(VoiceMouthEvent.Finished(id), end.await())
        }
    }

    @Test
    fun theMicrophoneOffOpensNothingAndReadAloudOffSynthesisesNothing() = exercise(microphoneOff = true, readAloud = false) {
        awaitMuted()
        say()
        assertEquals(0, mic.opens.value)
        assertEquals(0, synthesis)
        assertEquals(emptyList(), player.streams)
    }

    @Test
    fun switchingTheMicrophoneBackOnOpensTheCaptureOnce() = exercise(microphoneOff = true, readAloud = true) {
        awaitMuted()
        controls.setMicrophoneMuted(false)
        awaitListening()
    }

    @Test
    fun turningTheMicrophoneOffClosesTheCapture() = exercise(microphoneOff = false, readAloud = true) {
        awaitListening()
        controls.setMicrophoneMuted(true)
        mic.closes.first { it == 1 }
        scope.runCurrent()
        assertTrue(hearing.isActive, "the switch listener must survive capture shutdown")
        assertEquals(1, mic.opens.value)
        controls.setMicrophoneMuted(false)
        awaitListening(openings = 2)
    }

    private fun checkReadAloud(microphoneOff: Boolean, readAloud: Boolean) = exercise(microphoneOff, readAloud) {
        say()
        assertEquals(0, mic.opens.value, "reading text must not open the microphone")
        assertEquals(if (readAloud) 1 else 0, synthesis)
        assertEquals(readAloud, player.streams.sum() > 0)
    }

    @Test
    fun readAloudWorksWithMicrophoneOff() = checkReadAloud(microphoneOff = true, readAloud = true)

    @Test
    fun readAloudWorksWithoutOpeningAnEnabledMicrophone() = checkReadAloud(microphoneOff = false, readAloud = true)

    @Test
    fun enablingTheMicrophoneDoesNotEnableSpeech() = checkReadAloud(microphoneOff = false, readAloud = false)

    @Test
    fun withBothSwitchesOnTheCaptureOpensAndTheReplyIsSpoken() = exercise(microphoneOff = false, readAloud = true) {
        awaitListening()
        say()
        assertEquals(1, synthesis)
        assertTrue(player.streams.sum() > 0)
    }
}
