package ca.oculair.baken.data.voice.plugin

import android.os.Build
import android.os.Process
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalRecognizerSession
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.local.PreparedRecognizer
import ca.oculair.baken.data.voice.local.LanguageSupport
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ca.oculair.baken.data.voice.session.turnPolicy
import kotlin.time.TimeSource
import android.content.Context
import ca.oculair.baken.data.voice.audio.android.clientstore.speechModelCache
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private const val REVISION = "498b3147c4750e775a09d7de59778cbc600a9b82"
private val miskal = SpeechManifest(
    id = "miskal-en", displayName = "Miskal English", version = REVISION, kind = Role.LISTENING,
    license = "Apache-2.0", credits = "Freya Voice AI", languages = listOf("en"),
    files = listOf(
        Weight("miskal-en.fry", 5_854_208, "4e33219daf775b16fc2ea7decd5d8c689e833d67d9ad525382e9876e75b1030e"),
        Weight("spm-en-1024-v1.model", 15_934, "277660be595c3c99abecbcc7b5375507920cf76a6a6d7f765389cd3331f74d4f"),
    ),
    capabilities = Claims(externalVad = true),
)

/** Android catalog. Only an explicit installation opens a network connection. */
class AndroidSpeechPlugins(
    context: Context,
    private val setup: VoiceSetupStore,
    notice: (String) -> Unit,
) {
    private val files = synchronized(ownership) {
        shared ?: SpeechFiles(speechModelCache(context)).also { shared = it }
    }

    private companion object {
        val ownership = Mutex()
        var shared: SpeechFiles? = null
        var users = 0
    }
    private val supported = Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a"
    private val registry = SpeechRegistry(if (supported) listOf(miskal) else emptyList(), setup, files, notice)
    private val sources = miskal.files.associateWith { weight ->
        URL("https://huggingface.co/freyavoice/miskal-en/resolve/$REVISION/${weight.name}")
    }

    /** User-facing name from the manifest, falling back to the stable ID. */
    fun displayName(id: String): String = registry.engines.single { it.id == id }.displayName

    /** Installed or available listening engines, including their size and attribution. */
    fun catalog(visit: (String, String, String, Long, Boolean) -> Unit) {
        registry.engines.forEach { engine ->
            visit(engine.id, engine.languages.joinToString(), engine.license, engine.files.sumOf { it.size }, files.installed(engine))
        }
    }

    /** Refresh local installation state without downloading anything. */
    suspend fun restore() = files.restore(registry.engines)

    /** Select a verified local listener, or null for the platform default. */
    fun choose(id: String?) = registry.choose(Role.LISTENING, id)

    /** Download and verify the selected catalog entry. */
    suspend fun install(id: String, progress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        val engine = registry.engines.single { it.id == id }
        files.install(engine, progress) { weight ->
            val url = sources.getValue(weight)
            require(url.protocol == "https" && url.path.contains("/resolve/${engine.version}/"))
            url.openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 15_000
            }.getInputStream()
        }
    }

    /** Remove the model and clear any preference for it. */
    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        ownership.withLock {
            check(users == 0)
            files.remove(registry.engines.single { it.id == id })
        }
        if (setup.listeningEngineId == id) choose(null)
    }

    /** Resolve the listener against the session microphone, retaining its decoder until ear release. */
    fun listener(original: LocalSpeechRecognizer): LocalSpeechRecognizer = Listener(original)

    private inner class Listener(private val original: LocalSpeechRecognizer) :
        PreparedRecognizer, LanguageSupport, LocalSpeechRecognizer by original {
        private lateinit var source: AudioFrameSource
        private var decoder: MiskalDecoder? = null
        override var fellBack = false
        override val echoCancelled get() = this::source.isInitialized && source.echoCancelled && !fellBack
        override fun attach(source: AudioFrameSource) { this.source = source }
        override fun supports(language: String?) = language == null || miskal.languages.any {
            language.equals(it, true) || language.startsWith("$it-", true)
        }
        override fun availability(language: String?) =
            if (supports(language)) LocalSpeechAvailability.ON_DEVICE else LocalSpeechAvailability.UNAVAILABLE

        override suspend fun prepare(
            request: LocalRecognitionRequest,
            output: () -> Boolean,
            loaded: (Long) -> Unit,
        ): LocalRecognizerSession {
            if (fellBack) return original.open(request)
            val running = decoder ?: acquire(loaded)
            if (running == null) {
                fellBack = true
                return original.open(request)
            }
            val frames = { source.frames().map { Frame(it.samples, output()) } }
            val policy = setup.setup.value.tuning.turnPolicy(source.echoCancelled)
            val borrowed = object : BatchDecoder by running { override fun close() = Unit }
            return PluginRecognizer(miskal, frames, policy, echoCancelled = source.echoCancelled, batch = { borrowed }) {
                _, _ -> error("Batch decoder required")
            }.open(request)
        }

        private suspend fun acquire(loaded: (Long) -> Unit): MiskalDecoder? = ownership.withLock {
            restore()
            registry.resolve<MiskalDecoder?>(Role.LISTENING, { null }) { engine ->
                preload(engine, loaded).also {
                    synchronized(ownership) { users++ }
                    decoder = it
                }
            }
        }

        override fun release() {
            decoder?.close() ?: return
            decoder = null
            synchronized(ownership) { users-- }
        }
    }

    private suspend fun preload(engine: SpeechManifest, loaded: (Long) -> Unit): MiskalDecoder {
        val mark = TimeSource.Monotonic.markNow()
        val decoder = MiskalDecoder(files.directory(engine), MiskalJni)
        try {
            withContext(Dispatchers.IO) { System.loadLibrary("miskal") }
            decoder.preload()
            loaded(mark.elapsedNow().inWholeMilliseconds)
            return decoder
        } catch (missing: LinkageError) {
            decoder.close()
            throw IllegalStateException(missing)
        } catch (failure: Exception) {
            decoder.close()
            throw failure
        }
    }
}
