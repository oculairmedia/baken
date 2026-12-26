package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve RememberedMemory schema. */
@Serializable
internal data class RememberedMemory(
    val key: String,
    val value: String,
    val replaced: Boolean,
)
