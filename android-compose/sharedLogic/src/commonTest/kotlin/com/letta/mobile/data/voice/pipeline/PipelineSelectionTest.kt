package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.SpeechEndpointUrl
import com.letta.mobile.data.voice.VoiceEndpointSettings
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.consent.VoiceEndpointGrants
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.host.client.turn.HostTurnLink
import com.letta.mobile.data.voice.local.FakeLocalRecognizer
import com.letta.mobile.data.voice.local.LocalRecognitionEvent
import com.letta.mobile.data.voice.local.LocalSpeechRecognizer
import com.letta.mobile.data.voice.pipeline.factory.HostTriageEngineFactory
import com.letta.mobile.data.voice.pipeline.factory.HostTurnAccess
import com.letta.mobile.data.voice.responder.ClientMessageId
import com.letta.mobile.data.voice.responder.SentUtterance
import com.letta.mobile.data.voice.responder.VoiceChatSession
import com.letta.mobile.data.voice.responder.VoiceChatState
import com.letta.mobile.data.voice.session.EndpointVoiceEngineFactory
import com.letta.mobile.data.voice.session.VoiceAudio
import com.letta.mobile.data.voice.session.VoiceEngineRequest
import com.letta.mobile.data.voice.session.VoiceEngineSet
import com.letta.mobile.data.voice.session.VoiceSetup
import com.letta.mobile.data.voice.session.VoiceSetupStore
import com.letta.mobile.data.voice.session.choice.VoicePipeline
import com.letta.mobile.data.voice.vad.ear.ScriptedSource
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

    private class Audio(private val mic: AudioFrameSource, private val local: LocalSpeechRecognizer?) : VoiceAudio {
        override fun microphone(format: AudioFrameFormat): AudioFrameSource = mic

        override fun deviceChanges(): Flow<Unit> = emptyFlow()

        override fun speaker(): AudioPlayer = object : AudioPlayer {
            override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) = Unit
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

        store.setPipeline(VoicePipeline.HOST_TRIAGE)
        store.setWakeWord(true)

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
