package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.wake.assets.Sha256Digest
import com.letta.mobile.data.voice.wake.assets.WakeAssetId
import com.letta.mobile.data.voice.wake.assets.WakeWordAsset

/** A selectable openWakeWord model and its distribution terms. */
data class OpenWakeWordPhrase(
    /** Stable model identifier. */ val id: String,
    /** Label shown to the user. */ val spokenLabel: String,
    /** Model filename. */ val modelFile: String,
    /** Default detection threshold. */ val defaultThreshold: Float,
    /** Source and licensing caveat. */ val licenceNote: String,
    /** Pinned model metadata for asset verification. */ val asset: WakeWordAsset,
)

/** The prototype's fixed set of phrase models. */
object OpenWakeWordCatalog {
    private const val STOCK = "openWakeWord stock (CC BY-NC-SA)"
    private const val COMMUNITY = "Community model (personal use; training data not cleared for commercial use)"
    private const val APACHE = "Community model, Apache 2.0 (commercial use allowed; Alexa is an Amazon trademark)"

    /** Models in prototype display order. */
    val phrases: List<OpenWakeWordPhrase> = listOf(
        phrase("hey_jarvis_v0.1", "Hey Jarvis", 0.5f, STOCK,
            pin(1271370, "94a13cfe60075b132f6a472e7e462e8123ee70861bc3fb58434a73712ee0d2cb")),
        phrase("hey_mycroft_v0.1", "Hey Mycroft", 0.5f, STOCK,
            pin(857691, "c2a311e8fa1338de89c31b3b46dc4dffd4af2f9a8d6ddead48893c2d301b1f18")),
        phrase("alexa_v0.1", "Alexa", 0.5f, STOCK,
            pin(854246, "6ff566a01d12670e8d9e3c59da32651db1575d17272a601b7f8a39283dfbae3e")),
        phrase("hey_alba", "Hey Alba", 0.8f, COMMUNITY,
            pin(206975, "c7a319fccf5f826f2939e99d45865714933b447325aaa4bda76f9799ea1a3a9c")),
        phrase("computer_v2", "Computer / Hey Computer", 0.5f, COMMUNITY,
            pin(208138, "5e8157e8a0b2bbf4708452ccf8d0dc3397b6e81fba4dad097a8ba9192894ab3a")),
        phrase("hey_chatterbox", "Hey Chatterbox", 0.5f, COMMUNITY,
            pin(206987, "d9d8a6a2092d09e518a71293fff8dcc24417b0ff4d55177ad56abf0c1a6d0c00")),
        phrase("mirror_mirror", "Mirror Mirror", 0.5f, COMMUNITY,
            pin(208157, "c45a7a43fd988ff902c3d6586e24d1093574f2da95abf6719429841da5308267")),
        phrase("r2d2", "R2-D2", 0.5f, COMMUNITY,
            pin(208127, "d6caf6986429ea4de627e046f5f0f55c07c5288331797a18d73920a9838ab37c")),
        phrase("alexa_v1", "Alexa (Apache 2.0 model)", 0.5f, APACHE,
            pin(215505, "f8a87c0038ad0fc66c9ad544d214ae706daf45cba38ee5503d63f263a61fe41d")),
    )

    /** The preferred model, Hey Alba. */
    val default: OpenWakeWordPhrase = phrases.first { it.id == "hey_alba" }

    /** Creates the listener phrase using the selected model's default threshold. */
    fun wakePhrase(model: OpenWakeWordPhrase): WakePhrase =
        WakePhrase(model.spokenLabel, sensitivity = WakeSensitivity(1f - model.defaultThreshold))

    /** Shared spectrogram model. */
    val melAsset: WakeWordAsset = asset("melspectrogram.onnx", 1087958,
        "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f")

    /** Shared embedding model. */
    val embeddingAsset: WakeWordAsset = asset("embedding_model.onnx", 1326578,
        "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f")

    private fun phrase(id: String, label: String, threshold: Float, licence: String, pinned: Pair<Long, String>): OpenWakeWordPhrase {
        val filename = "$id.onnx"
        return OpenWakeWordPhrase(id, label, filename, threshold, licence, asset(filename, pinned.first, pinned.second))
    }

    private fun pin(size: Long, digest: String): Pair<Long, String> = size to digest

    private fun asset(name: String, size: Long, digest: String): WakeWordAsset =
        WakeWordAsset(WakeAssetId(name), size, Sha256Digest(digest))
}
