package ca.oculair.baken.data.beads.wire.payloads

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve CreateIssueWaitsFor schema. */
@Serializable
internal data class CreateIssueWaitsFor(
    @SerialName("spawner_id")
    val spawnerId: String,
    val gate: String? = null,
)
