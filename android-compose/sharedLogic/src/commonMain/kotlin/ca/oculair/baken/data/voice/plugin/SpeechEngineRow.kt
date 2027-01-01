package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest

/** Snapshot of one visible engine. Reading it never loads a library or touches the filesystem. */
interface SpeechEngineRow {
    /** Stable selection and installation key. */
    val id: String
    /** Display name from the manifest. */
    val name: String
    /** True for speech synthesis, false for recognition. */
    val speaking: Boolean
    /** Supported language tags in display order. */
    val languages: List<String>
    /** Model license. */
    val license: String
    /** Total download size in bytes. */
    val bytes: Long
    /** Whether verified weights are available locally. */
    val installed: Boolean
    /** Description of model tradeoffs. */
    val hint: String
    /** Model attribution. */
    val credits: String
    /** Installation, access and attribution resources. */
    val links: Map<String, String>
    /** Available voices in preference order. */
    val presets: List<String>
    /** Whether synthesis accepts a playback speed. */
    val adjustableSpeed: Boolean
}

internal fun SpeechManifest.row(installed: Boolean, links: Map<String, String>): SpeechEngineRow {
    val model = this
    return object : SpeechEngineRow {
        override val id = model.id
        override val name = displayName
        override val speaking = kind == Role.SPEAKING
        override val languages = model.languages.toList()
        override val license = model.license
        override val bytes = files.sumOf { it.size }
        override val installed = installed
        override val hint = model.hint
        override val credits = model.credits
        override val links = links.toMap()
        override val presets = capabilities.presets.toList()
        override val adjustableSpeed = capabilities.adjustableSpeed
    }
}
