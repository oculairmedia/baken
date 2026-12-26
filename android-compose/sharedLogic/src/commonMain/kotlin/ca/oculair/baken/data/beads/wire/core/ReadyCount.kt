package ca.oculair.baken.data.beads.wire.core

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve ReadyCount schema. */
@Serializable
internal data class ReadyCount(
    val total: Long,
)
