package ca.oculair.baken.data.beads.wire.mutations

import ca.oculair.baken.data.beads.wire.core.Issue
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve ReleaseIssueResponse schema. */
@Serializable
internal data class ReleaseIssueResponse(
    val issue: Issue,
    val changed: Boolean,
    val revision: String,
)
