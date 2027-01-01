package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

/**
 * Retry only before the first PCM. Once playback has begun the listener hears the prefix,
 * then a cut, not a replay: there is no reliable word boundary for the remaining audio.
 * Post one notice and use the route's original voice starting with the next sentence.
 */
internal class CatalogSpeech(
    private val selected: DeviceSpeech,
    private val fallback: () -> DeviceSpeech?,
    private val notice: () -> Unit,
) : DeviceSpeech {
    private var failed = false
    private val original = lazy(fallback)

    override fun stream(text: VoiceText, speed: SpeechSpeed) = flow {
        if (failed) return@flow emitAll(checkNotNull(original.value).stream(text, speed))
        var started = false
        emitAll(selected.stream(text, speed).onEach { started = true }.catch { failure ->
            failed = true
            selected.close()
            notice()
            if (!started) emitAll((original.value ?: throw failure).stream(text, speed))
        })
    }

    override fun close() {
        selected.close()
        if (original.isInitialized()) original.value?.close()
    }
}

internal fun localSpeaker(directory: File, nora: Boolean): Long {
    val resources = System.getProperty("compose.application.resources.dir")
    try {
        for (name in listOf("neutts", "neutts_bridge")) {
            if (resources == null) System.loadLibrary(name)
            else System.load(File(resources, System.mapLibraryName(name)).absolutePath)
        }
    } catch (failure: LinkageError) {
        throw IllegalStateException("Speech library unavailable", failure)
    }
    for (language in listOf("base", "english")) {
        val dest = directory.resolve("neutts-data/$language")
        dest.mkdirs()
        directory.resolve("$language.txt").copyTo(dest.resolve("acronyms.txt"), overwrite = true)
    }
    return NeuNative.open(directory.absolutePath.encodeToByteArray(), nora)
}

/** Decorate the existing audio port, leaving the default path lazy. */
internal class CatalogAudio(private val base: VoiceAudio, private val catalog: SpeechPlugins) : VoiceAudio by base {
    override val deviceSpeech get() = base.deviceSpeech || catalog.hasSpeaker()
    override fun selectedSpeech(owner: CoroutineScope, server: StreamingSpeechSynthesizer): DeviceSpeech? =
        if (!catalog.hasSpeaker()) null else catalog.openSpeaker(owner) { object : DeviceSpeech, StreamingSpeechSynthesizer by server {
            override fun close() = Unit
        } }

    override fun openSpeech(owner: CoroutineScope) = catalog.openSpeaker(owner) { base.openSpeech(owner) }
}

internal object SpeechCpu {
    external fun supported(): Boolean
}

/** Android arm64 uses baseline kernels. Never load x86 inference code to check CPU support. */
internal fun supportsSpeechCpu(): Boolean {
    if (System.getProperty("os.arch") !in listOf("amd64", "x86_64")) return true
    val root = System.getProperty("compose.application.resources.dir") ?: return false
    return try {
        System.load(File(root, System.mapLibraryName("neutts_cpu")).absolutePath)
        SpeechCpu.supported()
    } catch (_: LinkageError) {
        false
    }
}
