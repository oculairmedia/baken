package ca.oculair.baken.data.beads.wire.mutations

import ca.oculair.baken.data.beads.wire.core.Issue
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve UpdateIssueResponse schema. */
@Serializable
internal data class UpdateIssueResponse(
    val issue: Issue,
    val changed: Boolean,
    val revision: String,
)
