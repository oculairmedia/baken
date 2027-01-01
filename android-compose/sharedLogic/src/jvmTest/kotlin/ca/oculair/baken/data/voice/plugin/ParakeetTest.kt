package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.runtime.NativeBatchPort
import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.local.FakeLocalRecognizer
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Checks the shared listener pipeline without downloading model files. */
class ParakeetTest {
    private val setup = VoiceSetupStore(InMemorySecureSettingsStore(), null)
    private val ample = SpeechMemory(8_000_000_000, 4_000_000_000)

    private fun probes(load: (String) -> Unit) = SpeechLibraries(load, listOf(
        smallListener, largeListener, miniEngine().let { it.copy(native = it.native.copy(cpu = { true })) },
    ))

    @Test fun missingLibraryHidesOnlyParakeet() {
        val host = SpeechHost(File("."), true) { ample }
        val catalog = host.plugins(setup) { throw UnsatisfiedLinkError(it) }
        val ids = buildList { catalog.catalog { id, _, _, _, _ -> add(id) } }
        assertEquals(listOf(miskal.id), ids)
        val original = FakeLocalRecognizer()
        assertTrue(original === catalog.listener(original))
    }

    @Test fun settingsProbeOnce() = runBlocking {
        val calls = mutableListOf<String>()
        val caller = Thread.currentThread()
        val libraries = probes { assertFalse(Thread.currentThread() === caller); calls.add(it) }
        val host = SpeechHost(File("."), true) { ample }
        fun rows() = buildList { host.plugins(setup, libraries).catalog { id, _, _, _, _ -> add(id) } }
        assertEquals(listOf(miskal.id), rows())
        assertTrue(calls.isEmpty())
        repeat(2) { host.plugins(setup, libraries).restore() }
        assertEquals(listOf(miskal.id, parakeet.id), rows())
        assertEquals(listOf("miskal", "onnxruntime", "sherpa-onnx-c-api", "parakeet", "neutts", "neutts_bridge"), calls)
    }

    @Test fun missingProbeIsolated() = runBlocking {
        val host = SpeechHost(File("."), true) { ample }
        val catalog = host.plugins(setup, probes { if (it == "parakeet") throw UnsatisfiedLinkError() })
        catalog.restore()
        assertEquals(listOf(miskal.id), buildList { catalog.catalog { id, _, _, _, _ -> add(id) } })
        assertEquals(listOf(mini.id), buildList { catalog.speakers { id, _, _, _, _, _ -> add(id) } })
    }

    @Test fun independentLibraries() {
        val calls = mutableListOf<String>()
        val libraries = probes { calls.add(it) }
        libraries.requireReady(mini, ample)
        assertEquals(listOf("neutts", "neutts_bridge"), calls)
        calls.clear()
        libraries.requireReady(parakeet, ample)
        assertEquals(listOf("onnxruntime", "sherpa-onnx-c-api", "parakeet"), calls)
        calls.clear()
        libraries.requireReady(miskal, ample)
        assertEquals(listOf("miskal"), calls)
    }

    @Test fun spaceAndResume() = runBlocking {
        val root = createTempDirectory().toFile()
        try {
            val engine = SpeechPluginTest().fixture("ear")
            val files = SpeechFiles(root)
            val error = assertFails { files.resume(engine, {}, { 0 }) { _, _ -> error("network") } }
            assertEquals("speech.space", error.message)
            assertFails {
                files.resume(engine, { throw IOException() }) { _, _ -> "a".byteInputStream() }
            }
            assertFalse(files.installed(engine))
            files.resume(engine, {}) { _, offset ->
                assertEquals(1L, offset)
                "bc".byteInputStream()
            }
            assertTrue(files.installed(engine))
        } finally { root.deleteRecursively() }
    }

    @Test fun memoryAndSwitch() = runBlocking {
        val root = createTempDirectory().toFile()
        try {
            val files = SpeechFiles(root)
            val base = SpeechPluginTest().fixture("ear")
            val models = listOf(base.copy(id = miskal.id), base.copy(id = parakeet.id))
            models.forEach { files.install(it) { "abc".byteInputStream() } }
            val registry = SpeechRegistry(models, setup, files) {}
            var memory = SpeechMemory(8_000_000_000, 100)
            val ports = mutableListOf<String>()
            val definitions = models.zip(listOf(smallListener, largeListener)) { model, definition ->
                definition.copy(manifest = model, factory = BatchFactory { ports.add(model.id); Probe() })
            }
            val catalog = SpeechPlugins(setup, ModelPool(files), registry, { memory }, SpeechLibraries({}, definitions))
            catalog.choose(miskal.id)
            val first = catalog.listener(FakeLocalRecognizer()) as CatalogListener
            assertTrue(first.start {})
            catalog.choose(parakeet.id)
            assertEquals(parakeet.id, setup.listeningEngineId)
            memory = ample
            assertTrue(first.start {})
            first.release()
            val next = catalog.listener(FakeLocalRecognizer()) as CatalogListener
            assertTrue(next.start {})
            next.release()
            assertEquals(listOf(miskal.id, parakeet.id), ports)
        } finally { root.deleteRecursively() }
    }

    @Test fun sharedDecoder() = runBlocking {
        NativeBatchDecoder(File("."), Probe()).use { worker ->
            worker.preload()
            assertEquals(VoiceText("Hello."), worker.submit(shortArrayOf(1)).await())
        }
    }

    private class Probe : NativeBatchPort {
        override fun open(directory: File) = 1L
        override fun decode(handle: Long, samples: ShortArray) = "Hello."
        override fun release(handle: Long) = Unit
    }
}
