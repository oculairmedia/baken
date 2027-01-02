package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.local.FakeLocalRecognizer
import ca.oculair.baken.data.voice.session.EndpointVoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceEngineRequest
import ca.oculair.baken.data.voice.session.VoiceSetup
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.pipeline.HostSimulator
import ca.oculair.baken.data.voice.pipeline.factory.HostTriageEngineFactory
import ca.oculair.baken.data.voice.pipeline.factory.HostTurnAccess
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.yield
import ca.oculair.baken.data.voice.local.LocalVoiceEar
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.VoiceEndpointSettings
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.flow.Flow
import kotlin.test.Test
import kotlin.test.assertEquals
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList

class SpeakingFactoryTest {
    internal class Fake : NeuPort {
        val words = mutableListOf<String>()
        val done = CompletableDeferred<Unit>()
        override fun open(root: ByteArray, nora: Boolean) = 1L
        override fun release(handle: Long) = Unit
        override fun speak(handle: Long, text: ByteArray, sink: AudioSink): Boolean {
            val word = text.decodeToString()
            if (word == "fail") return false
            // Recorded before the sound goes out: playing the last chunk ends the test.
            words.add(word)
            return sink.accept(shortArrayOf(1))
        }
    }

    internal class Audio(val fake: Fake) : VoiceAudio by ListenerFactoryTest.Audio(
        ListenerFactoryTest.Mic(), FakeLocalRecognizer(),
    ) {
        var notices = 0
        var played = 0

        /** The first sample of every chunk, in the order the speaker got them. */
        val heard = mutableListOf<Short>()
        override fun speaker(owner: CoroutineScope) = object : AudioPlayer {
            override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) {
                chunks.collect {
                    heard += it.samples.first()
                    if (++played == 3) fake.done.complete(Unit)
                }
            }
        }
        override fun openSpeech(owner: CoroutineScope) = CatalogSpeech(
            NeuSpeech(owner, fake) { fake.open(byteArrayOf(), false) },
            { PluginSpeech { fake.words.add(it.value); flowOf(PcmChunk(shortArrayOf(1), PcmFormat())) } },
            { notices++ },
        )
    }

    private fun exercise(host: Boolean) = runBlocking {
        withTimeout(6000) {
            val fake = Fake()
            val audio = Audio(fake)
            val cascade = EndpointVoiceEngineFactory(audio, { MockEngine { error("network") } })
            val factory = HostTriageEngineFactory(cascade, audio, HostTurnAccess { HostSimulator() })
            val setup = VoiceSetup(
                endpoint = VoiceEndpointSettings(if (host) SpeechEndpointUrl("http://127.0.0.1:8880") else null),
                pipeline = if (host) VoicePipeline.HOST_TRIAGE else VoicePipeline.CASCADE,
            )
            val request = VoiceEngineRequest(ListenerFactoryTest.Session, setup, null, { VoiceEndpointGrants() }, this)
            val set = factory.create(request)
            val words = listOf("first", "fail", "last")
            try {
                words.forEachIndexed { i, word ->
                    set.engines.mouth.speak(SpeechSegment(SpeechSegmentId(i.toLong()), VoiceText(word)))
                }
                set.engines.mouth.flush()
                fake.done.await()
                assertEquals(words, fake.words)
                assertEquals(1, audio.notices)
            } finally {
                set.engines.mouth.stop()
                set.release()
            }
        }
    }

    @Test fun uncancelledMicPausesUntilPlaybackEnds() = runBlocking {
        withTimeout(6000) {
            val recognizer = FakeLocalRecognizer(echoCancelled = false)
            val ear = LocalVoiceEar(recognizer)
            val listener = launch { ear.listen().collect {} }
            val port = Fake()
            val speech = NeuSpeech(this, port) { 1L }
            try {
                while (recognizer.recognitions.isEmpty() || !recognizer.current.collecting) yield()
                speech.stream(VoiceText("test")).collect {
                    ear.setOutputActive(true)
                    while (recognizer.current.collecting) yield()
                    assertEquals(1, recognizer.recognitions.size)
                }
                ear.setOutputActive(false)
                while (recognizer.recognitions.size < 2) yield()
            } finally {
                listener.cancelAndJoin()
                ear.close()
                speech.close()
            }
        }
    }

    @Test fun partialSentenceNeverReplays() = runBlocking {
        val heard = mutableListOf<String>()
        var notices = 0
        val selected = PluginSpeech { flow {
            emit(PcmChunk(shortArrayOf(1), PcmFormat()))
            error("interrupted synthesis")
        } }
        val fallback = PluginSpeech { heard.add(it.value); flowOf(PcmChunk(shortArrayOf(2), PcmFormat())) }
        val speech = CatalogSpeech(selected, { fallback }) { notices++ }
        speech.use {
            assertEquals(1, it.stream(VoiceText("first")).toList().single().samples.single().toInt())
            assertEquals(2, it.stream(VoiceText("next")).toList().single().samples.single().toInt())
        }
        assertEquals(listOf("next"), heard)
        assertEquals(1, notices)
    }

    @Test fun orderedCascadeFallback() = exercise(false)
    @Test fun orderedHostFallback() = exercise(true)
    @Test fun presetSurvivesRestart() {
        val store = InMemorySecureSettingsStore()
        VoiceSetupStore(store, null).speakingPreset = "Nora"
        assertEquals("Nora", VoiceSetupStore(store, null).speakingPreset)
    }
}
