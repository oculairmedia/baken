package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.VoiceEndpointSettings
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.pcm.PcmAudio
import ca.oculair.baken.data.voice.audio.pcm.WavCodec
import ca.oculair.baken.data.voice.consent.EndpointOrigin
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrant
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import ca.oculair.baken.data.voice.consent.VoiceEndpointPayload
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.host.HostVoiceEndpoint
import ca.oculair.baken.data.voice.host.HostVoiceSetupStatus
import ca.oculair.baken.data.voice.host.SpeechContext
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.session.EndpointVoiceEngineFactory
import ca.oculair.baken.data.voice.session.HostVoiceRoutingTest
import ca.oculair.baken.data.voice.session.VoiceEngineRequest
import ca.oculair.baken.data.voice.session.VoiceSessionServices
import ca.oculair.baken.data.voice.session.VoiceSetup
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.content.OutgoingContent
import java.io.RandomAccessFile
import java.util.Collections
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class EndpointSpeakerTest {
    private class Server : HostVoiceEndpoint by HostVoiceRoutingTest.RecordingEndpoint() {
        /** The sentences asked for. Two requests may be open at once, so their arrival order says nothing. */
        val spoken: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val url = SpeechEndpointUrl("http://127.0.0.1:8880")
        val origin = checkNotNull(EndpointOrigin.of(url))
        override fun synthesize(text: VoiceText, context: SpeechContext) = flowOf(PcmChunk(samplesOf(text.value), PcmFormat())).also {
            spoken.add(text.value)
        }
        fun engine() = MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val word = WORDS.single { body.contains("\"$it\"") }
            spoken.add(word)
            respond(WavCodec.encode(PcmAudio(samplesOf(word), PcmFormat())))
        }
        fun route(host: Boolean): VoiceRoute = if (host) {
            VoiceRoute.Host(this, HostVoiceSetupStatus(1, true, baseUrl = url.value), origin)
        } else VoiceRoute.Direct
    }

    private companion object {
        val WORDS = listOf("first", "fail", "second", "last")

        /** The first sample of a sentence's audio names the sentence. */
        const val FIRST_SAMPLE = 100

        fun wordOf(sample: Short): String = WORDS[sample - FIRST_SAMPLE]

        fun samplesOf(word: String): ShortArray = shortArrayOf((FIRST_SAMPLE + WORDS.indexOf(word)).toShort(), 2, 3)
    }

    private class Installed : AutoCloseable {
        val root = createTempDirectory().toFile()
        val setup = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        val port = SpeakingFactoryTest.Fake()
        var reads = 0
        val files = SpeechFiles(root) { file ->
            reads++
            mini.files.single { it.name == file.name }.sha256
        }
        val registry = SpeechRegistry(listOf(mini), setup, files) {}
        private val voice = miniEngine(port).let { it.copy(native = it.native.copy(cpu = { true })) }
        val plugins = SpeechPlugins(setup, ModelPool(files), registry, { SpeechMemory(0, 0) }, SpeechLibraries({}, listOf(voice)))
        suspend fun install() {
            val directory = files.directory(mini)
            directory.mkdirs()
            mini.files.forEach { weight ->
                RandomAccessFile(directory.resolve(weight.name), "rw").use { it.setLength(weight.size) }
            }
            plugins.restore()
            plugins.chooseSpeaker(mini.id)
        }
        override fun close() { root.deleteRecursively() }
    }

    private fun exercise(host: Boolean, chosen: Boolean, fail: Boolean = false) = runBlocking {
        withTimeout(6000) {
            Installed().use { fixture ->
                if (chosen) fixture.install()
                val server = Server()
                val output = SpeakingFactoryTest.Audio(fixture.port)
                val audio = fixture.plugins.audio(output)
                val factory = EndpointVoiceEngineFactory(audio, server::engine)
                val setup = VoiceSetup(endpoint = VoiceEndpointSettings(server.url))
                val grant = VoiceEndpointGrant(server.origin, VoiceEndpointPayload.TEXT_FOR_SYNTHESIS)
                val request = VoiceEngineRequest(ListenerFactoryTest.Session, setup, null, { VoiceEndpointGrants().with(grant) },
                    this, VoiceSessionServices.standalone(setup), server.route(host))
                val set = factory.create(request)
                val words = listOf("first", if (fail) "fail" else "second", "last")
                try {
                    words.forEachIndexed { index, word ->
                        set.engines.mouth.speak(SpeechSegment(SpeechSegmentId(index.toLong()), VoiceText(word)))
                    }
                    set.engines.mouth.flush()
                    fixture.port.done.await()
                    val expected = if (!chosen) words else if (fail) words.drop(1) else emptyList()
                    assertEquals(expected.toSet(), server.spoken.toSet())
                    assertEquals(expected.size, server.spoken.size, "each sentence is asked for once")
                    if (!chosen) assertEquals(words, output.heard.map(::wordOf), "heard in the order of the reply")
                    assertEquals(words - expected.toSet(), fixture.port.words)
                    assertEquals(fail, fixture.setup.speakerFailed.value)
                    if (!chosen) assertEquals(0, fixture.reads)
                } finally {
                    set.engines.mouth.stop()
                    set.release()
                }
            }
        }
    }

    @Test fun unsupportedCpuKeepsListener() {
        Installed().use { fixture ->
            fixture.setup.speakingEngineId = mini.id
            val engines = listOf(smallListener, miniEngine().let { it.copy(native = it.native.copy(cpu = { false })) })
            val host = SpeechHost(fixture.root, true) { SpeechMemory(0, 0) }
            val plugins = host.plugins(fixture.setup, SpeechLibraries({ check(it == "miskal") }, engines))
            runBlocking { plugins.restore() }
            val listeners = plugins.rows().filterNot { it.speaking }.map { it.id }
            assertEquals(listOf("miskal-en"), listeners)
            assertEquals(emptyList(), plugins.rows().filter { it.speaking })
            val original = PluginSpeech { error("unused") }
            runBlocking { assertEquals(original, plugins.openSpeaker(this) { original }) }
        }
    }

    @Test fun directSelected() = exercise(false, true)
    @Test fun hostSelected() = exercise(true, true)
    @Test fun directDefault() = exercise(false, false)
    @Test fun hostDefault() = exercise(true, false)
    @Test fun directFallback() = exercise(false, true, true)
    @Test fun hostFallback() = exercise(true, true, true)
}
