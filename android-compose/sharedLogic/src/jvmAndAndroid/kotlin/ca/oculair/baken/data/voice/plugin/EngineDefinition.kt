package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest
import ca.oculair.baken.data.voice.plugin.manifest.Weight

import ca.oculair.baken.data.voice.plugin.runtime.DownloadRange
import ca.oculair.baken.data.voice.plugin.runtime.NativeBatchPort
import ca.oculair.baken.data.voice.plugin.runtime.NativeRequirements
import ca.oculair.baken.data.voice.plugin.runtime.gatedStream
import ca.oculair.baken.data.voice.plugin.runtime.modelStream
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.plugin.runtime.Packaging
import java.io.File
import java.net.URL
import kotlinx.coroutines.CoroutineScope

/** Immutable engine contract. The manifest supplies the row, attribution and presets. */
internal data class EngineDefinition(
    val manifest: SpeechManifest,
    val source: WeightSource,
    val native: NativeRequirements,
    val factory: EngineFactory,
    val links: Map<String, String> = emptyMap(),
    val packaging: Packaging = Packaging(emptyList()),
) {
    init { require((manifest.kind == Role.SPEAKING) == (factory is SpeakerFactory)) }
}

internal class WeightSource(private val gated: Boolean = false, private val address: (Weight) -> URL) {
    fun open(weight: Weight, offset: Long, token: () -> String?): java.io.InputStream {
        val range = DownloadRange(weight.size, offset)
        return if (gated) gatedStream(address(weight), token(), range) else modelStream(address(weight), null, range)
    }
}

internal fun hubWeights(repo: String, model: SpeechManifest) = WeightSource {
    URL("https://huggingface.co/$repo/resolve/${model.version}/${it.name}")
}

internal sealed interface EngineFactory
internal sealed interface ListenerFactory : EngineFactory
internal class BatchFactory(val port: () -> NativeBatchPort) : ListenerFactory
internal class StreamFactory(val open: (File, LocalRecognitionRequest, List<String>) -> NativeTurn) : ListenerFactory
internal class SpeakerFactory(
    val create: (CoroutineScope, String?, suspend () -> File) -> DeviceSpeech,
) : EngineFactory
