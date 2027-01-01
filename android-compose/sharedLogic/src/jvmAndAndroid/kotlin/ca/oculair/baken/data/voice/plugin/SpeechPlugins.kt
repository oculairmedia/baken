package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import kotlinx.coroutines.CoroutineScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val REVISION = "498b3147c4750e775a09d7de59778cbc600a9b82"
internal val miskal = SpeechManifest(
    id = "miskal-en", displayName = "Miskal English", version = REVISION, kind = Role.LISTENING,
    hint = "Small, fast",
    license = "Apache-2.0", credits = "Freya Voice AI", languages = listOf("en"),
    files = listOf(
        Weight("miskal-en.fry", 5_854_208, "4e33219daf775b16fc2ea7decd5d8c689e833d67d9ad525382e9876e75b1030e"),
        Weight("spm-en-1024-v1.model", 15_934, "277660be595c3c99abecbcc7b5375507920cf76a6a6d7f765389cd3331f74d4f"),
    ),
    capabilities = Claims(externalVad = true),
)

private class ModelRoots {
    private val pools = mutableMapOf<File, ModelPool>()
    @Synchronized fun shared(root: File) = pools.getOrPut(root) { ModelPool(SpeechFiles(root)) }
}

private val roots = ModelRoots()

/**
 * Budget the highest measured peak (Linux x64, ORT 1.22, four threads: 1,469,420 KiB rounded
 * up to 1,435 MiB) plus 613 MiB: 160 MiB for NeuTTS and 453 MiB for audio and heap growth.
 * Use the same conservative estimate on Android and Windows pending measurements with that runtime.
 * Android already subtracts its low-memory threshold. Check only when opening the model.
 */
internal class SpeechMemory(val total: Long, val available: Long) {
    val supported get() = total >= 6_000_000_000L
    fun requireRoom() = check(supported && available >= (1435L + 613L) * 1024 * 1024) { "speech.memory" }
}

internal class SpeechHost(val root: File, val supported: Boolean, val memory: () -> SpeechMemory)

private fun parakeetAvailable(load: (String) -> Unit): Boolean = try {
    listOf("onnxruntime", "sherpa-onnx-c-api", "parakeet").forEach(load)
    true
} catch (_: LinkageError) {
    false
} catch (_: SecurityException) {
    false
} catch (_: IllegalStateException) {
    false
}

internal fun SpeechHost.plugins(setup: VoiceSetupStore, load: (String) -> Unit): SpeechPlugins {
    val catalog = buildList {
        addAll(supportedEngines(supported, ::supportsSpeechCpu))
        if (supported && memory().supported) {
            if (parakeetAvailable(load)) add(parakeet)
        }
    }
    return catalogPlugins(root, catalog, setup, memory) { engine ->
        if (engine == parakeet) {
            ParakeetJni
        } else {
            load("miskal")
            MiskalJni
        }
    }
}

internal fun supportedEngines(supported: Boolean, cpu: () -> Boolean) =
    listOf(miskal, mini).filter { supported && (it != mini || cpu()) }

internal fun catalogPlugins(
    root: File,
    engines: List<SpeechManifest>,
    setup: VoiceSetupStore,
    memory: () -> SpeechMemory = { SpeechMemory(0, 0) },
    load: (SpeechManifest) -> NativeBatchPort,
): SpeechPlugins {
    val pool = roots.shared(root)
    val registry = SpeechRegistry(engines, setup, pool.files) {}
    return SpeechPlugins(setup, pool, registry, memory, library = load)
}

/** Shared settings and session binding. Only explicit installation opens a network connection. */
class SpeechPlugins internal constructor(
    private val setup: VoiceSetupStore,
    private val pool: ModelPool,
    private val registry: SpeechRegistry,
    private val memory: () -> SpeechMemory = { SpeechMemory(0, 0) },
    private val speakerPort: NeuPort = NeuNative,
    private val library: (SpeechManifest) -> NativeBatchPort,
) {
    private val files = pool.files
    /** User-facing name from the manifest, falling back to the stable ID. */
    fun displayName(id: String): String = registry.engines.single { it.id == id }.displayName

    /** Model tradeoff and source attribution for the settings row. */
    fun details(id: String): String = registry.engines.single { it.id == id }.run { "$hint / $credits" }

    /** Installed or available listening engines, including their size and attribution. */
    fun catalog(visit: (String, String, String, Long, Boolean) -> Unit) {
        registry.engines.filter { it.kind == Role.LISTENING }.forEach { engine ->
            visit(engine.id, engine.languages.joinToString(), engine.license, engine.files.sumOf { it.size }, files.installed(engine))
        }
    }

    /** Installation links and attribution for the selected catalog entry. */
    fun speakerDetails(id: String): Map<String, String> = if (id == mini.id) miniDetails() else emptyMap()

    /** Whether this speaker follows the playback speed control. */
    fun adjustableSpeed(id: String): Boolean = registry.engines.single { it.id == id }.capabilities.adjustableSpeed

    /** Speaking entries and their declared presets. */
    fun speakers(visit: (String, String, String, Long, Boolean, List<String>) -> Unit) {
        registry.engines.filter { it.kind == Role.SPEAKING }.forEach { item ->
            visit(item.id, item.languages.joinToString(), item.license, item.files.sumOf { it.size },
                files.installed(item), item.capabilities.presets)
        }
    }

    /** Select an installed local speaker or return to the default. */
    fun chooseSpeaker(id: String?) = registry.choose(Role.SPEAKING, id)

    /** Refresh local installation state without downloading anything. */
    suspend fun restore() = files.restore(registry.engines)

    /** Select a verified local listener, or null for the platform default. */
    fun choose(id: String?) {
        registry.choose(Role.LISTENING, id)
    }

    /** Download and verify the selected catalog entry. */
    suspend fun install(id: String, progress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        val engine = registry.engines.single { it.id == id }
        files.resume(engine, progress) { weight, offset ->
            if (engine == mini) miniDownload(weight, setup.downloadToken, offset)
            else engine.download(weight, offset)
        }
    }

    /** Remove the model and clear any preference for it. */
    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        pool.remove(registry.engines.single { it.id == id })
        if (setup.speakingEngineId == id) chooseSpeaker(null)
        if (setup.listeningEngineId == id) choose(null)
    }

    /** Decorate device output without replacing endpoint routing. */
    fun audio(base: VoiceAudio): VoiceAudio = CatalogAudio(base, this)

    internal fun hasSpeaker() = registry.engines.any { it.kind == Role.SPEAKING && it.id == setup.speakingEngineId }

    internal fun openSpeaker(owner: CoroutineScope, fallback: () -> DeviceSpeech?): DeviceSpeech? {
        if (!hasSpeaker()) return fallback()
        val preset = setup.speakingPreset
        val speech = NeuSpeech(owner, speakerPort) {
            check(files.verify(mini))
            val path = files.directory(mini)
            if (speakerPort === NeuNative) localSpeaker(path, preset == "Nora")
            else speakerPort.open(path.absolutePath.encodeToByteArray(), preset == "Nora")
        }
        return CatalogSpeech(speech, fallback) { setup.speakerFailed.value = true }
    }

    /** Resolve the listener against the session microphone, retaining its decoder until ear release. */
    fun listener(original: LocalSpeechRecognizer): LocalSpeechRecognizer =
        selectedListener(original, setup) {
            if (registry.engines.none { it.id == setup.listeningEngineId }) original
            else CatalogListener(original, setup, registry, pool) { engine ->
                if (engine.id == parakeet.id) memory().requireRoom()
                library(engine)
            }
        }
}
