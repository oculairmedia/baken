package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.model.CanvasCheckpointId
import ca.oculair.baken.data.model.CanvasId
import kotlinx.serialization.Serializable

/**
 * Snapshot checkpoint representing a point-in-time state of a [CanvasDocument].
 */
@Serializable
data class CanvasCheckpoint(
    val checkpointId: CanvasCheckpointId,
    val canvasId: CanvasId,
    val revision: Long,
    val lamport: Long,
    val sceneJson: String,
    val actorId: String,
    val description: String = "",
    val createdAtEpochMs: Long = 0L,
)
