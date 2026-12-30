package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.document.DocumentAcl
import ca.oculair.baken.data.document.DocumentBackend
import ca.oculair.baken.data.document.DocumentReducer
import ca.oculair.baken.data.document.SharedDocument
import ca.oculair.baken.data.document.SharedDocumentOptions
import ca.oculair.baken.data.model.CanvasId
import kotlinx.serialization.json.Json

/**
 * The canvas as a [SharedDocument] kind: a board folds its ops exactly as [CanvasSession] does
 * ([CanvasOpProjector.project] on the stored scene, one revision per batch), so a board opened
 * through the primitive and one opened through the session write the same scene.
 */
private object CanvasDocumentReducer : DocumentReducer<CanvasOp, CanvasDocument> {
    private val json = Json { encodeDefaults = true }

    override fun reduce(snapshot: CanvasDocument, ops: List<CanvasOp>, nowEpochMs: Long): CanvasDocument =
        snapshot.copy(
            revision = snapshot.revision + 1L,
            sceneJson = CanvasOpProjector.project(snapshot.sceneJson, ops),
            updatedAtEpochMs = nowEpochMs,
        )

    override fun sizeOf(op: CanvasOp): Long = json.encodeToString(CanvasOp.serializer(), op).length.toLong()

    override fun aclOf(snapshot: CanvasDocument): DocumentAcl? = snapshot.acl

    override fun lamportOf(snapshot: CanvasDocument): Long = CanvasOpProjector.maxLamport(snapshot.sceneJson)
}

/** A board opened as a [SharedDocument]. */
private typealias SharedCanvasDocument = SharedDocument<CanvasId, CanvasOp, CanvasDocument>

/** How a board's history is bounded and reported; tagged for canvas telemetry by default. */
internal typealias CanvasDocumentOptions = SharedDocumentOptions<CanvasId, CanvasOp, CanvasDocument>

/**
 * Opens board `seed.id` as a [SharedDocument] over the canvas's own stores - in the apps, the
 * Automerge notebook repository ([NotebookCanvasDocumentStore]) and the canvas op log - so the
 * persistence format is the one every board already has. [seed] is the board when the store has
 * none.
 *
 * The open board's [CanvasSession] still writes through those stores directly; folding its write
 * path into the primitive is the follow-up.
 */
internal suspend fun openCanvasDocument(
    seed: CanvasDocument,
    store: CanvasDocumentStore,
    opLog: CanvasOpLog,
    options: CanvasDocumentOptions = CanvasDocumentOptions(tag = "CanvasDocument"),
): SharedCanvasDocument = SharedDocument.open(seed, DocumentBackend(CanvasDocumentReducer, store, opLog), options)
