package ca.oculair.baken.data.voice.plugin

/** Snapshot of one visible engine. Reading it never loads a library or touches the filesystem. */
class SpeechEngineRow(
    /** Stable selection and installation key. */
    val id: String,
    /** Display name from the manifest. */
    val name: String,
    /** True for speech synthesis, false for recognition. */
    val speaking: Boolean,
    /** Supported language tags in display order. */
    val languages: List<String>,
    /** Model license. */
    val license: String,
    /** Total download size in bytes. */
    val bytes: Long,
    /** Whether verified weights are available locally. */
    val installed: Boolean,
    /** Description of model tradeoffs. */
    val hint: String,
    /** Model attribution. */
    val credits: String,
    /** Installation, access and attribution resources. */
    val links: Map<String, String>,
    /** Available voices in preference order. */
    val presets: List<String>,
    /** Whether synthesis accepts a playback speed. */
    val adjustableSpeed: Boolean,
)
