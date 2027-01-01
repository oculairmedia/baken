package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Claims
import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest
import ca.oculair.baken.data.voice.plugin.manifest.Weight

import ca.oculair.baken.data.voice.plugin.runtime.NativeBatchPort
import ca.oculair.baken.data.voice.plugin.runtime.NativeRequirements
import ca.oculair.baken.data.voice.plugin.runtime.Packaging
import java.io.File

private const val REPO = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8"

internal val parakeet = SpeechManifest(
    id = "parakeet-v2", displayName = "Parakeet TDT 0.6B v2", kind = Role.LISTENING,
    hint = "Large, more accurate",
    version = "c71fb9dd741f3f98f5149db796c59affd29341f3",
    license = "CC BY 4.0", credits = "NVIDIA, int8 export by sherpa-onnx", languages = listOf("en"),
    files = listOf(
        Weight("encoder.int8.onnx", 652_282_309, "928beda4b0aeebed5f577a60d7047a798228073fc3d32782ed3e7526f5760353"),
        Weight("decoder.int8.onnx", 7_257_753, "4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41"),
        Weight("joiner.int8.onnx", 1_739_080, "77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428"),
        Weight("tokens.txt", 9_384, "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d"),
    ),
    capabilities = Claims(externalVad = true, punctuation = true),
)

internal val largeListener = EngineDefinition(
    parakeet, hubWeights(REPO, parakeet),
    NativeRequirements(listOf("onnxruntime", "sherpa-onnx-c-api", "parakeet"), total = 6_000_000_000L, peak = 1435),
    BatchFactory { ParakeetJni },
    packaging = Packaging(listOf(ParakeetJni::class.java), suppliedByAndroid = setOf("onnxruntime")),
)

internal object ParakeetJni : NativeBatchPort {
    override fun open(directory: File) = load(parakeet.files.map { directory.resolve(it.name).path }.toTypedArray())
    private external fun load(paths: Array<String>): Long
    external override fun decode(handle: Long, samples: ShortArray): String?
    external override fun release(handle: Long)
}
