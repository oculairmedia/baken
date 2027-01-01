package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Claims
import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest

import ca.oculair.baken.data.voice.plugin.runtime.Frame

import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent as Event
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.plugin.runtime.NativeRequirements
import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
import ca.oculair.baken.data.voice.local.FakeLocalRecognizer
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.SamplePosition
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class SpeechPluginTest {
    internal fun fixture(name: String): SpeechManifest {
        val path = "docs/reference/contracts/speech-engine-v1/$name.json"
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve(path).exists() }
        return SpeechManifest.decode(root.resolve(path).readText())
    }

    @Test
    fun controlsFollowClaims() {
        assertEquals("LISTENING", fixture("ear").kind.name)
        assertEquals("SPEAKING", fixture("future").kind.name)
        assertTrue(fixture("ear").capabilities.partials)
        assertTrue(fixture("mouth").capabilities.record)
        val newer = fixture("future").capabilities
        assertFalse(newer.record)
        assertTrue(newer.described)
        assertFalse(newer.streaming)
    }

    @Test
    fun selectionAndPublication() = runTest {
        val settings = Memory()
        val engine = fixture("ear")
        val root = createTempDirectory().toFile()
        val files = SpeechFiles(root)
        val notices = mutableListOf<String>()
        fun registry() = SpeechRegistry(listOf(engine), VoiceSetupStore(settings, null), files) { notices.add(it) }
        try {
            val registry = registry()
            assertNull(registry.chosen(Role.LISTENING))
            assertFails { files.install(engine) { "bad".byteInputStream() } }
            assertFails { files.install(engine) { "a".byteInputStream() } }
            assertFails { registry.choose(Role.LISTENING, engine.id) }
            files.install(engine) { "abc".byteInputStream() }
            registry.choose(Role.LISTENING, engine.id)
            val restarted = registry()
            assertEquals(engine, restarted.chosen(Role.LISTENING))
            files.remove(engine)
            repeat(2) { assertEquals("old", restarted.resolve(Role.LISTENING, { "old" }) { "new" }) }
            assertEquals(1, notices.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun extraPairThroughCatalog() = runTest {
        val root = createTempDirectory().toFile()
        val setup = VoiceSetupStore(Memory(), null)
        val host = SpeechHost(root, true) { SpeechMemory(0, 0) }
        val extra = extraEngines()
        val plugins = host.plugins(setup, SpeechLibraries({}, builtInEngines + extra))
        try {
            extra.forEach { SpeechFiles(root).install(it.manifest) { "abc".byteInputStream() } }
            plugins.restore()
            plugins.choose(extra.first().manifest.id)
            plugins.chooseSpeaker(extra.last().manifest.id)
            val ear = plugins.listener(FakeLocalRecognizer()) as CatalogListener
            val mouth = checkNotNull(plugins.audio(ListenerFactoryTest.Audio(ListenerFactoryTest.Mic(), ear)).openSpeech(this))
            try {
                assertExtraText(ear)
                assertEquals(7, mouth.stream(VoiceText("done")).toList().single().samples.single().toInt())
            } finally {
                ear.release()
                mouth.close()
            }
        } finally { root.deleteRecursively() }
    }

    private fun extraEngines(): List<EngineDefinition> {
        val ear = fixture("ear")
        val mouth = ear.copy(id = "another-voice", kind = Role.SPEAKING, capabilities = Claims(streaming = true))
        val offline = WeightSource { error("installed") }
        val local = NativeRequirements(emptyList())
        val stream = StreamFactory { _, _, _ -> FakeTurn() }
        val sound = SpeakerFactory { _, _, directory ->
            PluginSpeech { flow { directory(); emit(PcmChunk(shortArrayOf(7), PcmFormat())) } }
        }
        return listOf(EngineDefinition(ear, offline, local, stream), EngineDefinition(mouth, offline, local, sound))
    }

    private suspend fun assertExtraText(ear: CatalogListener) {
        ear.attach(object : AudioFrameSource by ListenerFactoryTest.Mic() {
            override fun frames() = flow {
                for (sample in 2..4) emit(AudioFrame(shortArrayOf(sample.toShort()), SamplePosition(sample.toLong())))
            }
        })
        ear.prepare(LocalRecognitionRequest(), { false }) {}.use { session ->
            assertEquals(Event.Final(VoiceText("done")), session.recognize().events.toList().last())
        }
    }

    @Test
    fun orderedTurns() = runTest {
        val session = PluginRecognizer(fixture("ear"), {
            flowOf(Frame(shortArrayOf(2)), Frame(shortArrayOf(3)), Frame(shortArrayOf(4)))
        }) { _, _ -> FakeTurn() }.open(LocalRecognitionRequest())
        val events = session.recognize().events.toList()
        assertEquals(listOf(Event.Ready, Event.Partial(VoiceText("2")), Event.EndOfSpeech, Event.Final(VoiceText("done"))), events)
        val pending = session.recognize()
        session.close()
        assertTrue(pending.events.toList().isEmpty())
    }

    @Test
    fun cancelledStreamReleasesProducer() = runTest {
        var closed = false
        val speech = PluginSpeech {
            flow {
                try {
                    repeat(3) { emit(PcmChunk(shortArrayOf(it.toShort()), PcmFormat())) }
                } finally {
                    closed = true
                }
            }
        }
        assertEquals(listOf<Short>(0, 1), speech.stream(VoiceText("hello")).take(2).toList().map { it.samples.single() })
        assertTrue(closed)
    }

    @Test
    fun verifiedOpen() = runTest {
        val engine = fixture("ear")
        val root = createTempDirectory().toFile()
        var hashes = 0
        val files = SpeechFiles(root) { hashes++; engine.files.single().sha256 }
        val notices = mutableListOf<String>()
        val registry = SpeechRegistry(listOf(engine), VoiceSetupStore(Memory(), null), files) { notices.add(it) }
        try {
            files.install(engine) { "abc".byteInputStream() }
            registry.choose(Role.LISTENING, engine.id)
            repeat(100) { assertEquals(engine, registry.chosen(Role.LISTENING)) }
            assertEquals(0, hashes)
            repeat(2) {
                assertEquals("original", registry.resolve(Role.LISTENING, { "original" }) { error("open") })
            }
            assertEquals(1, hashes)
            val file = files.directory(engine).resolve(engine.files.single().name)
            assertTrue(file.setLastModified(file.lastModified() + 5000))
            assertTrue(files.verify(engine))
            assertEquals(2, hashes)
            file.writeText("shorter or longer")
            assertFalse(files.verify(engine))
            assertEquals(1, notices.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun upgrade() = runTest {
        val engine = fixture("ear")
        val next = engine.copy(version = "2")
        val root = createTempDirectory().toFile()
        val files = SpeechFiles(root)
        try {
            files.install(engine) { "abc".byteInputStream() }
            assertFails { files.install(next) { throw java.io.IOException() } }
            assertTrue(files.installed(engine))
            assertTrue(files.directory(engine).exists())
            files.install(next) { "abc".byteInputStream() }
            assertTrue(files.installed(next))
            assertFalse(files.directory(engine).exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private class FakeTurn : NativeTurn {
        private var last = 0
        override fun push(samples: ShortArray) { last = samples.single().toInt() }
        override fun partial() = VoiceText(last.toString())
        override fun finalText() = if (last >= 3) VoiceText("done") else null
        override fun finish() = Unit
        override fun close() = Unit
    }

    private class Memory : SecureSettingsStore {
        val data = mutableMapOf<String, String>()
        override fun getString(key: String, defaultValue: String?) = data[key] ?: defaultValue
        override fun putString(key: String, value: String) { data[key] = value }
        override fun remove(key: String) { data.remove(key) }
        override fun clear() = data.clear()
    }
}
