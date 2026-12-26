package ca.oculair.baken.data.beads.wire.payloads

import ca.oculair.baken.data.beads.wire.core.IssueWithDependencyMetadata
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve RelatedIssues schema. */
@Serializable
internal data class RelatedIssues(
    val items: List<IssueWithDependencyMetadata>,
)
