package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Role

import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import kotlinx.coroutines.CoroutineScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class ModelRoots {
    private val pools = mutableMapOf<File, ModelPool>()
    @Synchronized fun shared(root: File) = pools.getOrPut(root) { ModelPool(SpeechFiles(root)) }
}

private val roots = ModelRoots()

internal class SpeechHost(val root: File, val supported: Boolean, val memory: () -> SpeechMemory)

internal fun SpeechHost.plugins(setup: VoiceSetupStore, load: (String) -> Unit) = plugins(setup, SpeechLibraries(load))

internal fun SpeechHost.plugins(setup: VoiceSetupStore, libraries: SpeechLibraries): SpeechPlugins {
    val pool = roots.shared(root)
    val engines = if (supported) libraries.definitions.map { it.manifest } else emptyList()
    val registry = SpeechRegistry(engines, setup, pool.files) {}
    return SpeechPlugins(setup, pool, registry, memory, libraries)
}

/** Shared settings and session binding. Only explicit installation opens a network connection. */
class SpeechPlugins internal constructor(
    private val setup: VoiceSetupStore,
    private val pool: ModelPool,
    private val registry: SpeechRegistry,
    private val memory: () -> SpeechMemory,
    private val libraries: SpeechLibraries,
) {
    private val files = pool.files
    private val selectedSpeaker get() = registry.engines.find { it.kind == Role.SPEAKING && it.id == setup.speakingEngineId }
    private val visible get() = registry.engines.filter(libraries::visible)

    /** Visible engines in settings order: listeners first, then speakers. Uses cached probes only. */
    fun rows(): List<SpeechEngineRow> = visible.sortedBy { it.kind }.map { engine ->
        SpeechEngineRow(
            id = engine.id,
            name = engine.displayName,
            speaking = engine.kind == Role.SPEAKING,
            languages = engine.languages,
            license = engine.license,
            bytes = engine.files.sumOf { it.size },
            installed = files.installed(engine),
            hint = engine.hint,
            credits = engine.credits,
            links = libraries[engine].links,
            presets = engine.capabilities.presets,
            adjustableSpeed = engine.capabilities.adjustableSpeed,
        )
    }

    /** Select an installed local speaker or return to the default. */
    fun chooseSpeaker(id: String?) = registry.choose(Role.SPEAKING, id)

    /** Refresh local installation state without downloading anything. */
    suspend fun restore() = withContext(Dispatchers.IO) {
        if (registry.engines.isNotEmpty()) libraries.probe(memory())
        files.restore(visible)
    }

    /** Select a verified local listener, or null for the platform default. */
    fun choose(id: String?) {
        registry.choose(Role.LISTENING, id)
    }

    /** Download and verify the selected catalog entry. */
    suspend fun install(id: String, progress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        val engine = registry.engines.single { it.id == id }
        files.resume(engine, progress) { weight, offset ->
            libraries[engine].source.open(weight, offset) { setup.downloadToken }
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

    internal val hasSpeaker get() = selectedSpeaker != null

    internal fun openSpeaker(owner: CoroutineScope, fallback: () -> DeviceSpeech?): DeviceSpeech? {
        val engine = selectedSpeaker ?: return fallback()
        if (libraries.rejected(engine)) {
            setup.speakerFailed.value = true
            return fallback()
        }
        val factory = libraries[engine].factory as SpeakerFactory
        val speech = factory.create(owner, setup.speakingPreset) {
            libraries.requireReady(engine, memory())
            check(files.verify(engine))
            files.directory(engine)
        }
        return CatalogSpeech(speech, fallback) { setup.speakerFailed.value = true }
    }

    /** Resolve the listener against the session microphone, retaining its decoder until ear release. */
    fun listener(original: LocalSpeechRecognizer): LocalSpeechRecognizer =
        selectedListener(original, setup) {
            if (registry.engines.none { it.id == setup.listeningEngineId }) original
            else CatalogListener(original, setup, registry, pool) { engine ->
                libraries.requireReady(engine, memory())
                libraries[engine].factory as ListenerFactory
            }
        }
}
