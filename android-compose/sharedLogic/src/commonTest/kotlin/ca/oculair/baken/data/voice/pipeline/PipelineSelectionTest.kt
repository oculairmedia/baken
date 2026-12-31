package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.VoiceEndpointSettings
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.host.client.turn.HostTurnLink
import ca.oculair.baken.data.voice.local.FakeLocalRecognizer
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.pipeline.factory.HostTriageEngineFactory
import ca.oculair.baken.data.voice.pipeline.factory.HostTurnAccess
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.SentUtterance
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.responder.VoiceChatState
import ca.oculair.baken.data.voice.session.EndpointVoiceEngineFactory
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.session.VoiceEngineRequest
import ca.oculair.baken.data.voice.session.VoiceEngineSet
import ca.oculair.baken.data.voice.session.VoiceSetup
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.vad.ear.ScriptedSource
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The pipeline behind the one voice loop follows the stored setting, from the same engine factory the
 * app builds: the cascade by default and wherever the host pipeline cannot run, the host's triage when
 * chosen and everything it needs is there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PipelineSelectionTest {
    private val microphone = ScriptedSource(emptyList())
    private val host = HostSimulator()

    private var closes = 0
    private var speaking = false

    private inner class Audio(private val mic: AudioFrameSource, private val local: LocalSpeechRecognizer?) : VoiceAudio {
        override fun openSpeech(owner: CoroutineScope) = object : DeviceSpeech {
            override fun stream(text: VoiceText, speed: SpeechSpeed): Flow<PcmChunk> = flow {
                speaking = true
                try {
                    awaitCancellation()
                } finally {
                    speaking = false
                }
            }

            override fun close() { closes++ }
        }

        override fun microphone(format: AudioFrameFormat): AudioFrameSource = mic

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

    private fun TestScope.build(pipeline: VoicePipeline, recognizer: FakeLocalRecognizer?, link: HostTurnLink?): VoiceEngineSet {
        val audio = Audio(microphone, recognizer)
        val cascade = EndpointVoiceEngineFactory(audio, { MockEngine { error("no request in these tests") } })
        val factory = HostTriageEngineFactory(cascade, audio, HostTurnAccess { link })
        val setup = VoiceSetup(endpoint = VoiceEndpointSettings(SpeechEndpointUrl("http://127.0.0.1:8880")), pipeline = pipeline)
        val set = factory.create(VoiceEngineRequest(Session, setup, null, { VoiceEndpointGrants() }, backgroundScope))
        backgroundScope.launch { set.engines.ear.listen().collect { } }
        runCurrent()
        return set
    }

    @Test
    fun sessionStopsAndClosesDeviceVoice() = runTest {
        val set = build(VoicePipeline.HOST_TRIAGE, FakeLocalRecognizer(), host)
        set.engines.mouth.speak(SpeechSegment(SpeechSegmentId(1), VoiceText("Hello.")))
        runCurrent()
        assertTrue(speaking)
        set.engines.mouth.stop()
        set.release()
        runCurrent()
        assertTrue(!speaking)
        assertEquals(1, closes)
    }

    @Test
    fun theCascadeIsTheDefaultAndNeverTouchesTheHost() = runTest {
        val recognizer = FakeLocalRecognizer()
        val set = build(VoicePipeline.CASCADE, recognizer, host)
        assertTrue(set.engines.ear !is ServerTriageEar)
        assertTrue(set.engines.responder !is TriageResponder)
        assertTrue(host.requests.isEmpty())
    }

    @Test
    fun hostTriageBuildsThePipelineEnginesOnTheLocalRecogniser() = runTest {
        val recognizer = FakeLocalRecognizer()
        val set = build(VoicePipeline.HOST_TRIAGE, recognizer, host)
        assertTrue(set.engines.ear is ServerTriageEar)
        assertTrue(set.engines.responder is TriageResponder)
        assertEquals(1, recognizer.recognitions.size, "the device's own recogniser listens")
        assertEquals(0, microphone.opens, "no second capture is opened")
    }

    @Test
    fun hostTriageNeedsAHostThatServesTheContract() = runTest {
        val set = build(VoicePipeline.HOST_TRIAGE, FakeLocalRecognizer(), link = null)
        assertTrue(set.engines.ear !is ServerTriageEar, "without a host the cascade runs")
    }

    @Test
    fun hostTriageNeedsARecogniserOnThisDevice() = runTest {
        val set = build(VoicePipeline.HOST_TRIAGE, recognizer = null, link = host)
        assertTrue(set.engines.ear !is ServerTriageEar)
    }

    @Test
    fun aTurnTheDeviceHeardGoesToTheHostAsText() = runTest {
        val recognizer = FakeLocalRecognizer()
        val set = build(VoicePipeline.HOST_TRIAGE, recognizer, host)
        val ended = mutableListOf<VoiceEarEvent.EndOfTurn>()
        backgroundScope.launch { set.engines.ear.listen().collect { if (it is VoiceEarEvent.EndOfTurn) ended += it } }
        runCurrent()
        recognizer.current.send(
            LocalRecognitionEvent.Ready,
            LocalRecognitionEvent.Partial(VoiceText("hello")),
            LocalRecognitionEvent.EndOfSpeech,
            LocalRecognitionEvent.Final(VoiceText("hello")),
        )
        runCurrent()
        assertEquals(listOf(VoiceText("hello")), host.requests.map { it.text })
    }

    @Test
    fun theSettingsAreStoredAndTheCascadeIsTheDefault() {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        assertEquals(VoicePipeline.CASCADE, store.setup.value.pipeline)
        assertEquals(false, store.setup.value.wakeWord)

        store.setPipelineAndWakeWord(VoicePipeline.HOST_TRIAGE, true)

        assertEquals(VoicePipeline.HOST_TRIAGE, store.setup.value.pipeline)
        assertEquals(true, store.setup.value.wakeWord)
        val stored = InMemorySecureSettingsStore().also {
            it.putString(VoiceSetupStore.KEY_PIPELINE, "HOST_TRIAGE")
            it.putString(VoiceSetupStore.KEY_WAKE_WORD, "true")
        }
        assertEquals(VoicePipeline.HOST_TRIAGE, VoiceSetupStore(stored, null).setup.value.pipeline)
        assertEquals(true, VoiceSetupStore(stored, null).setup.value.wakeWord)
    }

    @Test
    fun anUnknownStoredPipelineFallsBackToTheCascade() {
        val stored = InMemorySecureSettingsStore().also { it.putString(VoiceSetupStore.KEY_PIPELINE, "FUTURE") }
        assertEquals(VoicePipeline.CASCADE, VoiceSetupStore(stored, null).setup.value.pipeline)
    }
}
