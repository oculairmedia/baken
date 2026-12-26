package ca.oculair.baken.data.beads.wire.mutations

import ca.oculair.baken.data.beads.wire.core.Issue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve ClaimResponse schema. */
@Serializable
internal data class ClaimResponse(
    val issue: Issue,
    @SerialName("already_claimed")
    val alreadyClaimed: Boolean,
)
