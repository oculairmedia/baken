package ca.oculair.baken.data.beads.wire.mutations

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve ClaimRequest schema. */
@Serializable
internal data class ClaimRequest(
    val actor: String,
)
