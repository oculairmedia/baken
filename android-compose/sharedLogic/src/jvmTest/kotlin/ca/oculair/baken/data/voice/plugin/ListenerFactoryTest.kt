package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest
import ca.oculair.baken.data.voice.plugin.manifest.Weight

import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.SamplePosition
import ca.oculair.baken.data.voice.session.EndpointVoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceEngineRequest
import ca.oculair.baken.data.voice.session.VoiceEngineSet
import ca.oculair.baken.data.voice.session.VoiceSetup
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.session.choice.SharedEarMicrophone
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.pipeline.HostSimulator
import ca.oculair.baken.data.voice.pipeline.factory.HostTriageEngineFactory
import ca.oculair.baken.data.voice.pipeline.factory.HostTurnAccess
import ca.oculair.baken.data.voice.local.LocalHandoverReason
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlin.math.sin
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.VoiceEndpointSettings
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import ca.oculair.baken.data.voice.local.FakeLocalRecognizer
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.SentUtterance
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.responder.VoiceChatState
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which ear a session listens with: the setting, the device's recogniser, and the fallback. */
@OptIn(ExperimentalCoroutinesApi::class)
class ListenerFactoryTest {


    internal class Audio(private val mic: AudioFrameSource, private val local: LocalSpeechRecognizer?) : VoiceAudio {
        override fun microphone(format: AudioFrameFormat): AudioFrameSource = mic

        override fun deviceChanges(): Flow<Unit> = emptyFlow()

        override fun speaker(): AudioPlayer = object : AudioPlayer {
            override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) = Unit
        }

        override fun localRecognizer(): LocalSpeechRecognizer? = local
    }

    internal object Session : VoiceChatSession {
        override val state: StateFlow<VoiceChatState> = MutableStateFlow(VoiceChatState())

        override suspend fun send(text: VoiceText): SentUtterance = SentUtterance(ClientMessageId("m1"))

        override fun stopRun() = Unit
    }

    internal class Mic : AudioFrameSource, SharedEarMicrophone {
        override val format = AudioFrameFormat()
        override val echoCancelled = true
        var scripted: Flow<AudioFrame>? = null
        var paced = false
        var opens = 0
        var shared = false
        val done = CompletableDeferred<Unit>()
        override fun earShares(shares: Boolean) { shared = shares }
        override fun earSource() = this
        override suspend fun release() = Unit
        override fun reclaim() = Unit
        override fun frames() = flow {
            opens++
            scripted?.let { input -> input.collect { emit(it) }; return@flow }
            repeat(90) { frame ->
                val pcm = ShortArray(512) { if (frame in 20..48) (8000 * sin(it * 0.12)).toInt().toShort() else 0 }
                if (paced) kotlinx.coroutines.delay(4)
                emit(AudioFrame(pcm, SamplePosition(frame * 512L)))
            }
            done.complete(Unit)
            awaitCancellation()
        }
    }

    internal class Fixture(listenerId: String = parakeet.id) : AutoCloseable {
        val platform = FakeLocalRecognizer()
        val mic = Mic()
        val root = createTempDirectory().toFile()
        val settings = InMemorySecureSettingsStore()
        val setup = VoiceSetupStore(settings, null)
        var memory = SpeechMemory(8_000_000_000, 2_147_483_648)
        val manifest = SpeechManifest(listenerId, "1", Role.LISTENING, "test", "test", listOf("en"), listOf(
            Weight("miskal-en.fry", 1, "0".repeat(64)), Weight("spm-en-1024-v1.model", 1, "0".repeat(64)),
        ))
        var hashes = 0
        var notices = 0
        var loads = 0
        var fail = false
        val files = SpeechFiles(root) { file ->
            hashes++
            mini.files.find { it.name == file.name }?.sha256 ?: "0".repeat(64)
        }
        val registry = SpeechRegistry(listOf(manifest, mini), setup, files) { notices++ }
        val decoded = CompletableDeferred<Unit>()
        val loading = CompletableDeferred<Unit>()
        val freed = CompletableDeferred<Unit>()
        var original: LocalSpeechRecognizer = platform
        var onSamples: (ShortArray) -> Unit = {}
        var network = { MockEngine { error("network") } }
        var grants = VoiceEndpointGrants()
        var delayLoad = false
        val resume = java.util.concurrent.CountDownLatch(1)
        val pool = ModelPool(files)
        val port = object : MiskalPort {
            override fun load(weights: String, vocab: String): Long {
                loads++
                loading.complete(Unit)
                if (delayLoad) check(resume.await(4, java.util.concurrent.TimeUnit.SECONDS))
                return if (fail) 0 else 1
            }
            override fun decode(handle: Long, samples: ShortArray): String {
                check(samples.any { it.toInt() != 0 })
                onSamples(samples)
                decoded.complete(Unit)
                return "yes"
            }
            override fun release(handle: Long) { freed.complete(Unit) }
        }
        init {
            val dir = files.directory(manifest)
            dir.mkdirs()
            manifest.files.forEach { dir.resolve(it.name).writeText("x") }
            setup.listeningEngineId = manifest.id
        }
        var missing = false
        val speaker = SpeakingFactoryTest.Fake()
        suspend fun selectBoth() {
            val dir = files.directory(mini)
            dir.mkdirs()
            mini.files.forEach { weight ->
                java.io.RandomAccessFile(dir.resolve(weight.name), "rw").use { it.setLength(weight.size) }
            }
            plugins.restore()
            plugins.choose(manifest.id)
            plugins.chooseSpeaker(mini.id)
        }
        private val definition = builtInEngines.single { it.manifest.id == manifest.id }
            .copy(manifest = manifest, factory = BatchFactory { if (missing) throw UnsatisfiedLinkError() else port })
        private val voice = miniEngine(speaker).let { it.copy(native = it.native.copy(cpu = { true })) }
        val plugins = SpeechPlugins(setup, pool, registry, { memory }, SpeechLibraries({}, listOf(definition, voice)))
        fun listener() = plugins.listener(platform) as CatalogListener
        override fun close() { resume.countDown(); root.deleteRecursively() }
    }

    internal fun Fixture.build(scope: CoroutineScope, host: Boolean, mute: Boolean): VoiceEngineSet {
        val local = plugins.listener(original)
        val audio = plugins.audio(Audio(mic, local))
        val cascade = EndpointVoiceEngineFactory(audio, network, wake = { mic })
        val factory = HostTriageEngineFactory(cascade, audio, HostTurnAccess { HostSimulator() })
        val config = VoiceSetup(
            endpoint = VoiceEndpointSettings(SpeechEndpointUrl("http://127.0.0.1:8880")),
            tuning = setup.setup.value.tuning,
            pipeline = if (host) VoicePipeline.HOST_TRIAGE else VoicePipeline.CASCADE,
        )
        val request = VoiceEngineRequest(Session, config, null, { grants }, scope)
        request.controls.setMicrophoneMuted(mute)
        return factory.create(request)
    }

    private fun scenario(host: Boolean = false, mute: Boolean = false, test: suspend Fixture.(VoiceEngineSet) -> Unit) = runBlocking {
        withTimeout(6000) {
            Fixture().use { fixture ->
                val set = fixture.build(this, host, mute)
                val listen = launch { set.engines.ear.listen().collect {} }
                try { fixture.test(set) } finally { listen.cancelAndJoin(); set.release() }
            }
        }
    }

    @Test fun cancelBlockedRead() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val closed = java.util.concurrent.CountDownLatch(1)
        val stream = object : java.io.InputStream() {
            override fun read(): Int {
                started.complete(Unit)
                check(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return -1
            }
            override fun close() { closed.countDown() }
        }
        val transfer = launch(kotlinx.coroutines.Dispatchers.IO) {
            stream.interruptibleCopy { stream.read() }
        }
        started.await()
        withTimeout(2000) { transfer.cancelAndJoin() }
        assertEquals(0L, closed.count)
    }

    @Test fun windowsSelection() = runBlocking {
        Fixture().use { f ->
            val windows = ca.oculair.baken.data.voice.audio.desktop.desktopRecognition("Windows", f.platform)
            val ear = f.plugins.listener(windows) as CatalogListener
            ear.attach(f.mic)
            ear.prepare(LocalRecognitionRequest(), { false }) {}.use { it.recognize().events.collect {} }
            ear.release()
            assertTrue(f.decoded.isCompleted && f.platform.recognitions.isEmpty())
            f.setup.listeningEngineId = null
            assertTrue(f.plugins.listener(windows) === windows)
        }
    }

    @Test fun desktopRows() {
        Fixture().use { f ->
            fun rows(os: String, arch: String) =
                desktopPlugins(f.setup, os, arch).rows().filterNot { it.speaking }.map { it.id to it.name }
            assertEquals("miskal-en" to "Miskal English", rows("Windows 11", "amd64").first())
            assertEquals("miskal-en" to "Miskal English", rows("Linux", "amd64").first())
            assertTrue(rows("Linux", "arm64").isEmpty())
            assertTrue(rows("Mac OS X", "x86_64").isEmpty())
        }
    }

    @Test fun missingLibrary() = runBlocking {
        Fixture().use { f ->
            f.missing = true
            val ear = f.listener()
            repeat(2) { ear.prepare(LocalRecognitionRequest(), { false }) {}.close() }
            assertEquals(1, f.notices)
        }
    }

    @Test fun liveWordsThroughFactory() = runBlocking {
        Fixture().use { fixture ->
            fixture.mic.paced = true
            val set = fixture.build(this, false, false)
            try {
                val event = withTimeout(5000) {
                    set.engines.ear.listen().first { it is VoiceEarEvent.PartialTranscript }
                }
                assertEquals("yes", (event as VoiceEarEvent.PartialTranscript).text.value)
            } finally { set.release() }
        }
    }

    @Test fun chosenCascade() = scenario { decoded.await(); assertTrue(platform.recognitions.isEmpty()) }
    @Test fun chosenHost() = scenario(host = true) { decoded.await(); assertTrue(platform.recognitions.isEmpty()) }
    @Test fun muteSilences() = scenario(mute = true) { loading.await(); assertEquals(0, mic.opens); assertFalse(decoded.isCompleted) }
    @Test fun wakeShares() = scenario { decoded.await(); assertTrue(mic.shared); assertEquals(1, mic.opens) }
    @Test fun defaultNoCatalog() = runBlocking {
        Fixture().use { f ->
            f.setup.listeningEngineId = null
            val set = f.build(this, false, false)
            val listen = launch { set.engines.ear.listen().collect {} }
            withTimeout(3000) { while (f.platform.recognitions.isEmpty()) yield() }
            listen.cancelAndJoin()
            set.release()
            assertEquals(0, f.hashes)
        }
    }

    @Test fun lowMemoryKeepsSelection() = runBlocking {
        Fixture().use { f ->
            f.files.restore(listOf(f.manifest))
            f.memory = SpeechMemory(8_000_000_000, 2_147_483_647)
            f.plugins.choose(null)
            f.plugins.choose(parakeet.id)
            val set = f.build(this, false, false)
            val listen = launch { set.engines.ear.listen().collect {} }
            try {
                withTimeout(3000) { while (f.platform.recognitions.isEmpty()) yield() }
                assertEquals(LocalHandoverReason.ENGINE_UNAVAILABLE, set.handover.value)
            } finally {
                listen.cancelAndJoin()
                set.release()
            }
            assertEquals(0, f.loads)
            assertEquals(1, f.notices)
            assertEquals(parakeet.id, VoiceSetupStore(f.settings, null).listeningEngineId)
        }
    }

    @Test fun bothSelected() = runBlocking {
        for (id in listOf(miskal.id, parakeet.id)) Fixture(id).use { f ->
            f.selectBoth()
            val listener = f.listener()
            val speech = checkNotNull(f.plugins.openSpeaker(this) { null })
            try {
                assertTrue(listener.start {})
                speech.stream(VoiceText("first")).collect {}
                assertEquals(listOf("first"), f.speaker.words)
                assertEquals(id, f.setup.listeningEngineId)
                assertEquals(mini.id, f.setup.speakingEngineId)
            } finally {
                speech.close()
                listener.release()
            }
        }
    }

    @Test fun bothFailDuringOutput() = runBlocking {
        for (id in listOf(miskal.id, parakeet.id)) Fixture(id).use { f ->
            f.selectBoth()
            f.fail = true
            val set = f.build(this, false, false)
            set.engines.ear.setOutputActive(true)
            val listen = launch { set.engines.ear.listen().collect {} }
            val speech = checkNotNull(f.plugins.openSpeaker(this) { PluginSpeech { emptyFlow() } })
            try {
                withTimeout(3000) { while (set.handover.value != LocalHandoverReason.ENGINE_UNAVAILABLE) yield() }
                repeat(2) { speech.stream(VoiceText("fail")).collect {} }
                assertTrue(f.setup.speakerFailed.value)
                assertTrue(f.platform.recognitions.isEmpty())
                set.engines.ear.setOutputActive(false)
                withTimeout(3000) { while (f.platform.recognitions.isEmpty()) yield() }
                assertEquals(1, f.notices)
            } finally {
                speech.close()
                listen.cancelAndJoin()
                set.release()
            }
        }
    }

    @Test fun failedLoadPauses() = runBlocking {
        Fixture().use { f ->
            f.fail = true
            val set = f.build(this, false, false)
            set.engines.ear.setOutputActive(true)
            val listen = launch { set.engines.ear.listen().collect {} }
            withTimeout(3000) { while (set.handover.value != LocalHandoverReason.ENGINE_UNAVAILABLE) yield() }
            assertTrue(f.platform.recognitions.isEmpty())
            set.engines.ear.setOutputActive(false)
            withTimeout(3000) { while (f.platform.recognitions.isEmpty()) yield() }
            listen.cancelAndJoin()
            set.release()
            assertEquals(1, f.notices)
            assertEquals(1, f.loads)
        }
    }

    @Test fun recreateReuses() = runBlocking {
        Fixture().use { f ->
            val listener = f.listener()
            listener.attach(f.mic)
            repeat(2) {
                listener.prepare(LocalRecognitionRequest(), { false }) {}.use { session ->
                    repeat(2) { session.recognize().events.collect {} }
                }
            }
            listener.release()
            assertEquals(1, f.loads)
            assertEquals(2, f.hashes)
        }
    }

    @Test fun closeDuringPreload() = runBlocking {
        Fixture().use { f ->
            f.delayLoad = true
            val set = f.build(this, false, false)
            val listen = launch { set.engines.ear.listen().collect {} }
            withTimeout(3000) { f.loading.await() }
            set.release()
            f.resume.countDown()
            withTimeout(3000) { f.freed.await() }
            listen.cancelAndJoin()
            assertEquals(0, f.pool.users)
        }
    }
}
