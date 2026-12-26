package ca.oculair.baken.data.beads.wire.payloads

import ca.oculair.baken.data.beads.wire.core.Issue
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve BatchCreateResponse schema. */
@Serializable
internal data class BatchCreateResponse(
    val items: List<Issue>,
)
