package ca.oculair.baken.data.beads.wire.payloads

import ca.oculair.baken.data.beads.wire.core.Dependency
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve DependencyEdges schema. */
@Serializable
internal data class DependencyEdges(
    val items: List<Dependency>,
    val missing: List<String>,
)
