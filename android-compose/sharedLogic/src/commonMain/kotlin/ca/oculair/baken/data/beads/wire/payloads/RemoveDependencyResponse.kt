package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve RemoveDependencyResponse schema. */
@Serializable
internal data class RemoveDependencyResponse(
    val removed: Boolean,
)
