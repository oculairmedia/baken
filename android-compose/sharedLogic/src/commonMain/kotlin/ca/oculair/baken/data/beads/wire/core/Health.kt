package ca.oculair.baken.data.beads.wire.core

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve Health schema. */
@Serializable
internal data class Health(
    val status: String,
)
