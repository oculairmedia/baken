package ca.oculair.baken.data.voice.plugin.manifest

import kotlinx.serialization.Serializable
import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.SerialName

@Serializable
internal enum class Role {
    @SerialName("listening") LISTENING,
    @SerialName("speaking") SPEAKING,
}

private val safe = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")


@Serializable
internal data class SpeechManifest(
    val id: String,
    val version: String,
    val kind: Role,
    val license: String,
    val credits: String,
    val languages: List<String>,
    val files: List<Weight>,
    val capabilities: Claims = Claims(),
    val displayName: String = id,
    val hint: String = "",
) {
    /** Whether this engine understands [language]: one of its own, or a region of one (en-CA for en). Null asks for no language. */
    fun speaks(language: String?): Boolean = language == null || languages.any {
        language.equals(it, true) || language.startsWith("$it-", true)
    }

    init {
        require(id.matches(safe) && version.matches(safe))
        require(files.isNotEmpty())
        require(files.distinctBy { it.name.lowercase() }.size == files.size)
    }

    companion object {
        fun decode(text: String) = LettaJson.wire.decodeFromString<SpeechManifest>(text)
    }
}

@Serializable
internal data class Weight(val name: String, val size: Long, val sha256: String) {
    init {
        require(name.matches(safe) && size > 0)
        require(sha256.matches(Regex("[0-9a-f]{64}")))
    }
}

@Serializable
internal data class Claims(
    val partials: Boolean = false,
    val punctuation: Boolean = false,
    val endOfTurn: Boolean = false,
    val contextWords: Boolean = false,
    val externalVad: Boolean = false,
    val streaming: Boolean = false,
    val adjustableSpeed: Boolean = false,
    val presets: List<String> = emptyList(),
    val clone: SampleRules? = null,
    val described: Boolean = false,
    val wordTimes: Boolean = false,
) {
    val record get() = clone != null
}

@Serializable
internal data class SampleRules(
    val minSeconds: Int,
    val maxSeconds: Int,
    val formats: List<String>,
    val transcript: Boolean = false,
) {
    init {
        require(minSeconds in 1..maxSeconds && formats.isNotEmpty())
    }
}
