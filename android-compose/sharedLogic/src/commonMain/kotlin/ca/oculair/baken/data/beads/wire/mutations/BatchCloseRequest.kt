package ca.oculair.baken.data.beads.wire.mutations

import kotlinx.serialization.Serializable

/** Wire representation of the bd serve BatchCloseRequest schema. */
@Serializable
internal data class BatchCloseRequest(
    val actor: String,
    val items: List<BatchCloseItem>,
    val session: String? = null,
    val force: Boolean? = null,
)
