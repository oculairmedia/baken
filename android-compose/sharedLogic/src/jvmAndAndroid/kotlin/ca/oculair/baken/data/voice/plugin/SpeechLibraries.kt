package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest

import ca.oculair.baken.data.voice.plugin.runtime.NativeRequirements
import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
/** One cached dependency check per definition; a transient shortage is never cached. */
internal class SpeechLibraries(
    private val load: (String) -> Unit,
    val definitions: List<EngineDefinition> = builtInEngines,
) {
    private val catalog = definitions.associateBy { it.manifest }
    private val probes = catalog.mapValues { (_, definition) -> lazy { available(definition.native) } }
    @Volatile private var total: Long? = null

    operator fun get(engine: SpeechManifest) = catalog.getValue(engine)

    fun probe(memory: SpeechMemory) {
        total = memory.total
        catalog.forEach { (engine, definition) ->
            if (memory.total >= definition.native.total) probes.getValue(engine).value
        }
    }

    fun rejected(engine: SpeechManifest): Boolean {
        val probe = probes.getValue(engine)
        return probe.isInitialized() && !probe.value
    }

    fun visible(engine: SpeechManifest): Boolean {
        val needs = get(engine).native
        val probe = probes.getValue(engine)
        if ((total ?: 0L) < needs.total) return false
        return if (probe.isInitialized()) probe.value else needs.immediate
    }

    /** Reserve for the other selected role before either worker wins the race to load. */
    fun requireReady(engine: SpeechManifest, memory: SpeechMemory) {
        val needs = get(engine).native
        val other = definitions.filter { it.manifest.kind != engine.kind }.maxOfOrNull { it.native.peak } ?: 0L
        val bytes = (needs.peak + other + 453L) * 1024 * 1024
        if (needs.total > 0) check(memory.total >= needs.total && memory.available >= bytes) { "speech.memory" }
        check(probes.getValue(engine).value) { "Speech library unavailable" }
    }

    private fun available(needs: NativeRequirements): Boolean = try {
        check(needs.cpu())
        needs.libraries.forEach(load)
        true
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }
}
