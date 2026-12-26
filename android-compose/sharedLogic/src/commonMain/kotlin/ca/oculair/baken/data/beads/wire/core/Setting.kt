package ca.oculair.baken.data.beads.wire.core

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve Setting schema. */
@Serializable
internal data class Setting(
    val key: String,
    val value: String? = null,
    val redacted: Boolean,
)
