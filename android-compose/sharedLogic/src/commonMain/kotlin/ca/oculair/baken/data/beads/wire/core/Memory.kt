package ca.oculair.baken.data.beads.wire.core

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve Memory schema. */
@Serializable
internal data class Memory(
    val key: String,
    val value: String,
)
