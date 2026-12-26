package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve AddDependenciesResponse schema. */
@Serializable
internal data class AddDependenciesResponse(
    val added: List<DependencyEdge>,
)
