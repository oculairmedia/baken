package ca.oculair.baken.data.beads.wire.payloads

import ca.oculair.baken.data.beads.wire.core.IssueBlocking
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve BlockingAnnotations schema. */
@Serializable
internal data class BlockingAnnotations(
    val items: List<IssueBlocking>,
)
