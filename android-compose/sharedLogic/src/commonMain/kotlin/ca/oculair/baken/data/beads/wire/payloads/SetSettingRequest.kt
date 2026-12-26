package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve SetSettingRequest schema. */
@Serializable
internal data class SetSettingRequest(
    val value: String,
)
