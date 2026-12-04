package com.letta.mobile.data.voice.host.v2

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/**
 * The id of one wake phrase: the id of the catalogued model that detects it (for example `hey_alba`).
 * A phrase is identified by its model id, never by its display text, so renaming the text changes nothing.
 */
@JvmInline
@Serializable
value class WakePhraseId(
    /** The id. */
    val value: String,
) {
    /** Whether [value] follows the id grammar: lowercase letters, digits, `_`, `.` and `-`, at most 64 characters. */
    val valid: Boolean get() = value.length <= MAX_LENGTH && GRAMMAR.matches(value)

    override fun toString(): String = value

    private companion object {
        const val MAX_LENGTH = 64
        val GRAMMAR = Regex("[a-z0-9][a-z0-9_.-]*")
    }
}

/**
 * The identity of one paired device as the host knows it: the Iroh endpoint id the serving connection
 * authenticated, never a request parameter.
 */
@JvmInline
@Serializable
value class PairedPeerId(
    /** The authenticated endpoint id. */
    val value: String,
) {
    override fun toString(): String = "peer:${value.take(PREFIX)}"

    private companion object {
        const val PREFIX = 6
    }
}

/** The id the host mints for one voice turn; unique per submission. */
@JvmInline
@Serializable
value class VoiceTurnId(
    /** The id. */
    val value: String,
)
