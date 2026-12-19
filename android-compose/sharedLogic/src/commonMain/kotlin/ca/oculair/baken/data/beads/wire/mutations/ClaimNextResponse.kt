package ca.oculair.baken.data.beads.wire.mutations

import ca.oculair.baken.data.beads.wire.core.IssueWithCounts
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve ClaimNextResponse schema. */
@Serializable
data class ClaimNextResponse(
    val claimed: IssueWithCounts? = null,
)
