package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Wire representation of the bd serve ApplyBatchResponse schema. */
@Serializable
internal data class ApplyBatchResponse(
    val keys: JsonElement,
    val items: List<ApplyItemResult>,
)
