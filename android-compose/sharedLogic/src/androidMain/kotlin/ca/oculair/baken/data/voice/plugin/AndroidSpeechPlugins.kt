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
    id = "miskal-en", version = REVISION, kind = Role.LISTENING,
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
    private val files = SpeechFiles(speechModelCache(context))
    private val supported = Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a"
    private val registry = SpeechRegistry(if (supported) listOf(miskal) else emptyList(), setup, files, notice)
    private val sources = miskal.files.associateWith { weight ->
        URL("https://huggingface.co/freyavoice/miskal-en/resolve/$REVISION/${weight.name}")
    }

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
        files.remove(registry.engines.single { it.id == id })
        if (setup.listeningEngineId == id) choose(null)
    }

    internal fun listener(original: LocalSpeechRecognizer, source: AudioFrameSource): LocalSpeechRecognizer =
        object : PreparedRecognizer, LocalSpeechRecognizer by original {
            override val echoCancelled = source.echoCancelled
            override fun availability(language: String?) = LocalSpeechAvailability.ON_DEVICE
            override suspend fun prepare(
                request: LocalRecognitionRequest,
                output: () -> Boolean,
                loaded: (Long) -> Unit,
            ): LocalRecognizerSession {
                restore()
                return registry.resolve(Role.LISTENING, { original.open(request) }) { engine ->
                    val decoder = preload(engine, loaded)
                    val frames = { source.frames().map { Frame(it.samples, output()) } }
                    val policy = setup.setup.value.tuning.turnPolicy(source.echoCancelled)
                    PluginRecognizer(engine, frames, policy, echoCancelled = source.echoCancelled, batch = { decoder }) {
                        _, _ -> error("Batch decoder required")
                    }.open(request)
                }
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
