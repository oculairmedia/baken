package ca.oculair.baken.data.beads.wire.mutations

import ca.oculair.baken.data.beads.wire.core.Issue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve ReopenIssueResponse schema. */
@Serializable
internal data class ReopenIssueResponse(
    val issue: Issue,
    @SerialName("already_open")
    val alreadyOpen: Boolean,
    val revision: String,
)
