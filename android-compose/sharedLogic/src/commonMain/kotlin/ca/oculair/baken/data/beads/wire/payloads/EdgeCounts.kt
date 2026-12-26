package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve EdgeCounts schema. */
@Serializable
internal data class EdgeCounts(
    val anchors: List<AnchorEdgeCount>,
)
