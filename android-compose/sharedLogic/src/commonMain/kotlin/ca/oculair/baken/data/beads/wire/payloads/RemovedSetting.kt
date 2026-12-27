package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve RemovedSetting schema. */
@Serializable
internal data class RemovedSetting(
    val key: String,
)
