package ca.oculair.baken.data.beads.wire.core

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve CycleMember schema. */
@Serializable
internal data class CycleMember(
    val id: String,
    val issue: Issue? = null,
)
