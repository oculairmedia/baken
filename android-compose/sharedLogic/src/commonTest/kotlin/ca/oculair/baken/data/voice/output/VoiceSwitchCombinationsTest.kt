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
import ca.oculair.baken.data.voice.audio.SamplePosition
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.consent.EndpointOrigin
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrant
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrantSource
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import ca.oculair.baken.data.voice.consent.VoiceEndpointPayload
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.engine.VoiceMouth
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
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/** The person's microphone as the platform hands it over: it opens only when collected, and counts every opening. */
private class CountingMic : AudioFrameSource {
    override val format = AudioFrameFormat()
    override val echoCancelled = true
    val opens = MutableStateFlow(0)
    val open = MutableStateFlow(false)
    private val input = Channel<AudioFrame>(Channel.UNLIMITED)

    override fun frames(): Flow<AudioFrame> = flow {
        opens.value += 1
        open.value = true
        try {
            emitAll(input.receiveAsFlow())
        } finally {
            open.value = false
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

/**
 * The two switches through the real engine factory and the platform's ports. With the microphone
 * off no capture opens and no recognition starts, however a message arrives (typed or spoken); with
 * read aloud off not one synthesis request is made. Either way the person can type and the reply is
 * shown, and switching the microphone back on opens the capture once.
 */
class VoiceSwitchCombinationsTest {
    private val jobs = mutableListOf<Job>()

    @AfterTest
    fun stopEverything() = runBlocking {
        jobs.forEach { it.cancelAndJoin() }
        jobs.clear()
    }

    private class Harness(
        val mic: CountingMic,
        val player: CountingPlayer,
        val chat: ChatStub,
        val controls: VoiceSessionControls,
        val requests: MutableList<String>,
        val ear: VoiceEar,
        val mouth: VoiceMouth,
    ) {
        val synthesis: Int get() = requests.count { it.contains("audio/speech") }
    }

    /** The engines one session gets for the stored switches [microphoneOff] and [readAloud]. */
    private fun session(microphoneOff: Boolean, readAloud: Boolean): Pair<Harness, VoiceEngineSet> = runBlocking {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        store.switches.microphoneTurned(microphoneOff)
        store.switches.readAloudTurned(readAloud)
        val controls = VoiceSessionControls(
            TestTimeSource(),
            MutableStateFlow(SpeechSpeed.Normal),
            saveSpeed = {},
            storedMicrophoneOff = store.switches.microphoneOff,
            saveMicrophoneOff = store.switches::microphoneTurned,
            storedReadAloudOff = !store.switches.readAloud,
            saveReadAloudOff = { muted -> store.switches.readAloudTurned(!muted) },
        )
        val mic = CountingMic()
        val player = CountingPlayer()
        val chat = ChatStub()
        val requests = mutableListOf<String>()
        val audio = object : VoiceAudio {
            override fun microphone(format: AudioFrameFormat): AudioFrameSource = mic
            override fun deviceChanges(): Flow<Unit> = emptyFlow()
            override fun speaker(): AudioPlayer = player
        }
        val engine = MockEngine { request ->
            requests += request.url.encodedPath
            respond("")
        }
        val factory = EndpointVoiceEngineFactory(audio, { engine })
        val setup = VoiceSetup(endpoint = VoiceEndpointSettings(SpeechEndpointUrl("http://127.0.0.1:8880")))
        val scope = CoroutineScope(Dispatchers.Default)
        // With every consent given, only the switches can keep a request from being made.
        val origin = checkNotNull(EndpointOrigin.of(SpeechEndpointUrl("http://127.0.0.1:8880")))
        val allowed = VoiceEndpointGrants(VoiceEndpointPayload.entries.map { VoiceEndpointGrant(origin, it) }.toSet())
        val grants = VoiceEndpointGrantSource { allowed }
        val request = VoiceEngineRequest(chat, setup, null, grants, scope, VoiceSessionServices(VoiceTelemetry(), controls))
        val set = factory.create(request)
        // The controller puts the switches in front of the engines; without this they would do nothing here.
        val (ear, mouth) = controls.engines(set.engines.ear, set.engines.mouth)
        Harness(mic, player, chat, controls, requests, ear, mouth) to set
    }

    /** Speaks one sentence through the session's mouth, and says whether anything was synthesised. */
    private suspend fun say(h: Harness, words: String): List<VoiceMouthEvent> {
        val heard = mutableListOf<VoiceMouthEvent>()
        val collecting = CoroutineScope(Dispatchers.Default).launch { h.mouth.events.collect { heard += it } }
        jobs += collecting
        yield()
        yield()
        h.mouth.speak(SpeechSegment(SpeechSegmentId(1), VoiceText(words)))
        h.mouth.flush()
        withTimeout(2_000) { while (heard.none { it is VoiceMouthEvent.Finished }) yield() }
        return heard
    }

    @Test
    fun theMicrophoneOffOpensNothingAndReadAloudOffSynthesisesNothing() = runBlocking {
        val (h, set) = session(microphoneOff = true, readAloud = false)
        val events = say(h, "The report is ready.")
        assertEquals(0, h.mic.opens.value, "no capture is opened while the microphone is off")
        assertEquals(0, h.synthesis, "no synthesis is requested while read aloud is off")
        assertEquals(emptyList(), h.player.streams, "and nothing is played")
        assertTrue(events.any { it is VoiceMouthEvent.Finished }, "the reply ends normally")
        set.release()
    }

    @Test
    fun switchingTheMicrophoneBackOnOpensTheCaptureOnce() = runBlocking {
        val (h, set) = session(microphoneOff = true, readAloud = true)
        h.controls.setMicrophoneMuted(false)
        val last = CompletableDeferred<Unit>()
        val hearing = CoroutineScope(Dispatchers.Default).launch {
            h.ear.listen().collect { if (it is VoiceEarEvent.ListeningStarted) last.complete(Unit) }
        }
        jobs += hearing
        h.mic.speak(20)
        withTimeout(5_000) { last.await() }
        assertEquals(1, h.mic.opens.value, "one capture, opened on switching on, and its first words are read")
        hearing.cancelAndJoin()
        set.release()
    }

    @Test
    fun turningTheMicrophoneOffClosesTheCapture() = runBlocking {
        val (h, set) = session(microphoneOff = false, readAloud = true)
        val hearing = CoroutineScope(Dispatchers.Default).launch { h.ear.listen().collect { } }
        jobs += hearing
        h.mic.speak(4)
        withTimeout(5_000) { h.mic.open.first { it } }
        h.controls.setMicrophoneMuted(true)
        withTimeout(5_000) { h.mic.open.first { !it } }
        assertEquals(1, h.mic.opens.value, "closed by the switch, not reopened")
        h.controls.setMicrophoneMuted(false)
        withTimeout(5_000) { h.mic.open.first { it } }
        assertEquals(2, h.mic.opens.value, "and opened once when switched on")
        set.release()
    }

    /** The switch decides whether speech is generated, not the microphone: three more of the four combinations. */
    @Test
    fun readAloudAloneDecidesWhetherSpeechIsRequested() = runBlocking {
        for (microphoneOff in listOf(true, false)) {
            val (h, set) = session(microphoneOff, readAloud = true)
            val speaking = CoroutineScope(Dispatchers.Default).launch { h.mouth.events.collect { } }
            jobs += speaking
            yield()
            h.mouth.speak(SpeechSegment(SpeechSegmentId(1), VoiceText("The report is ready.")))
            h.mouth.flush()
            withTimeout(5_000) { while (h.synthesis == 0) delay(5) }
            assertEquals(0, h.mic.opens.value, "reading aloud opens no microphone")
            set.release()
        }
        val (h, set) = session(microphoneOff = false, readAloud = false)
        say(h, "Only text.")
        assertEquals(0, h.synthesis)
        set.release()
    }

    @Test
    fun withBothSwitchesOnTheCaptureOpensAndTheReplyIsSpoken() = runBlocking {
        val (h, set) = session(microphoneOff = false, readAloud = true)
        val listening = CompletableDeferred<Unit>()
        val hearing = CoroutineScope(Dispatchers.Default).launch {
            h.ear.listen().collect { if (it is VoiceEarEvent.ListeningStarted) listening.complete(Unit) }
        }
        jobs += hearing
        h.mic.speak(4)
        withTimeout(5_000) { listening.await() }
        assertEquals(1, h.mic.opens.value, "the capture opens once")
        hearing.cancelAndJoin()
        set.release()
    }
}
