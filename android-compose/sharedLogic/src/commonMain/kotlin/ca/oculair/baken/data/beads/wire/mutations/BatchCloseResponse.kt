package ca.oculair.baken.data.beads.wire.mutations

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve BatchCloseResponse schema. */
@Serializable
internal data class BatchCloseResponse(
    val outcomes: List<CloseOutcome>,
)
