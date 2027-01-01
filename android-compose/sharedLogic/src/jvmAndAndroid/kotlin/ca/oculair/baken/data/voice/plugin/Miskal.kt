package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Claims
import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest
import ca.oculair.baken.data.voice.plugin.manifest.Weight

import ca.oculair.baken.data.voice.plugin.runtime.NativeBatchPort
import ca.oculair.baken.data.voice.plugin.runtime.NativeRequirements
import ca.oculair.baken.data.voice.plugin.runtime.Packaging
import java.io.File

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

internal interface MiskalPort : NativeBatchPort {
    override fun open(directory: File): Long {
        val weights = directory.resolve("miskal-en.fry")
        val vocab = directory.resolve("spm-en-1024-v1.model")
        check(weights.isFile && vocab.isFile)
        return load(weights.path, vocab.path)
    }
    fun load(weights: String, vocab: String): Long
}

internal object MiskalJni : MiskalPort {
    external override fun load(weights: String, vocab: String): Long
    external override fun decode(handle: Long, samples: ShortArray): String?
    external override fun release(handle: Long)
}

internal val smallListener = EngineDefinition(
    miskal, hubWeights("freyavoice/miskal-en", miskal),
    NativeRequirements(listOf("miskal"), immediate = true), BatchFactory { MiskalJni },
    packaging = Packaging(listOf(MiskalJni::class.java)),
)
