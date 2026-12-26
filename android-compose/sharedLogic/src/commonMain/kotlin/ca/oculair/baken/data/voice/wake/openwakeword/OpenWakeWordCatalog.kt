package ca.oculair.baken.data.voice.wake.openwakeword

import ca.oculair.baken.data.voice.WakePhrase
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.voice.WakeModelId
import ca.oculair.baken.data.voice.WakeSensitivity
import ca.oculair.baken.data.voice.wake.assets.Sha256Digest
import ca.oculair.baken.data.voice.wake.assets.WakeAssetId
import ca.oculair.baken.data.voice.wake.assets.WakeWordAsset
import kotlinx.serialization.Serializable

/** One host-advertised model. [defaultSensitivity] uses the listener's 0..1 sensitivity scale. */
@Serializable
data class OpenWakeWordPhrase(
    /** Stable identity used in saved wake phrases. */ val modelId: WakeModelId,
    /** Human-readable label; not an identity. */ val label: String,
    /** Relative model filename on the host. */ val file: String,
    /** Lowercase SHA-256 of the exact model bytes. */ val sha256: String,
    /** Exact model size in bytes. */ val sizeBytes: Long,
    /** Suggested sensitivity; device settings remain authoritative. */ val defaultSensitivity: Float,
    /** Model source and licensing terms. */ val licence: String,
    /** True for models that must not be offered for commercial use. */ val devOnly: Boolean,
) {
    /** Asset metadata used by the engine and provisioner. */
    val asset: WakeWordAsset get() = WakeWordAsset(WakeAssetId(file), sizeBytes, Sha256Digest(sha256))

    /** Creates a fixed-set phrase with this stable identity and its suggested sensitivity. */
    fun wakePhrase(): WakePhrase = WakePhrase(label, sensitivity = WakeSensitivity(defaultSensitivity), modelId = modelId)
}

/** Host catalog document; malformed or ambiguous entries invalidate the whole document. */
@Serializable
internal data class OpenWakeWordCatalog(
    /** Available model entries. */ val entries: List<OpenWakeWordPhrase>,
) {
    /**
     * The entries that may be offered: dev-only (non-commercial) models only when [allowDevOnly], which
     * only debuggable builds pass. This is the one enforcement point for the licence flag.
     */
    fun offerable(allowDevOnly: Boolean): OpenWakeWordCatalog =
        if (allowDevOnly) this else OpenWakeWordCatalog(entries.filterNot { it.devOnly })

    /** Parsing and validation. */
    companion object {
        /** Parses JSON (unknown keys ignored, so a newer host stays compatible) and rejects duplicate or unsafe model entries. */
        fun parse(document: String): OpenWakeWordCatalog? = runCatching {
            require(document.length <= MAX_CATALOG_CHARS)
            LettaJson.wire.decodeFromString<OpenWakeWordCatalog>(document).also { it.validate() }
        }.getOrNull()
    }

    private fun validate() {
        require(entries.size in 1..MAX_ENTRIES)
        require(entries.map { it.modelId }.toSet().size == entries.size)
        require(entries.map { it.file.lowercase() }.toSet().size == entries.size)
        entries.forEach(::validatePhrase)
    }
}

private const val MAX_CATALOG_CHARS = 256 * 1024
private const val MAX_ENTRIES = 128
private const val MAX_MODEL_BYTES = 64L * 1024 * 1024
private val SAFE_MODEL_ID = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
private val SAFE_MODEL_FILE = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}\\.onnx")

private fun validatePhrase(phrase: OpenWakeWordPhrase) {
    require(SAFE_MODEL_ID.matches(phrase.modelId.value))
    require(SAFE_MODEL_FILE.matches(phrase.file) && ".." !in phrase.file)
    require(!phrase.file.equals(OpenWakeWordSharedModels.mel.id.value, ignoreCase = true))
    require(!phrase.file.equals(OpenWakeWordSharedModels.embedding.id.value, ignoreCase = true))
    require(WakePhrase.problemWith(phrase.label) == null && phrase.label == phrase.label.trim())
    require(phrase.sizeBytes in 1..MAX_MODEL_BYTES)
    require(phrase.defaultSensitivity in 0f..1f)
    require(phrase.licence.isNotBlank() && phrase.licence.length <= 1024)
    Sha256Digest(phrase.sha256)
}

/** Hard-coded pins for the shared, model-independent inference stages. */
internal object OpenWakeWordSharedModels {
    /** Mel-spectrogram model. */
    val mel: WakeWordAsset = asset("melspectrogram.onnx", 1087958,
        "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f")

    /** Embedding model. */
    val embedding: WakeWordAsset = asset("embedding_model.onnx", 1326578,
        "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f")

    private fun asset(name: String, size: Long, digest: String): WakeWordAsset =
        WakeWordAsset(WakeAssetId(name), size, Sha256Digest(digest))
}
