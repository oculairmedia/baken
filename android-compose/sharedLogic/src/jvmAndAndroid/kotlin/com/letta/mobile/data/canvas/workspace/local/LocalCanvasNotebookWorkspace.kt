package com.letta.mobile.data.canvas.workspace.local

import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.NotebookCanvasDocumentStore
import com.letta.mobile.data.canvas.NotebookDocumentId
import com.letta.mobile.data.canvas.NotebookLocalStore
import com.letta.mobile.data.canvas.notes.LocalNotebookNoteBackend
import com.letta.mobile.data.model.CanvasId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Bind the current canvas to the actual local notebook repository, using its semantic lookup.
 * The existing local human principal must have explicit read AND write authority. Missing ACLs,
 * foreign IDs, retired/moved identities and read-only storage refuse access; none grants authority.
 * The same check runs under the notebook lock before every load, mutation and durability retry.
 */
fun localCanvasNotebookWorkspaceFactory(
    notebooks: NotebookLocalStore,
    canvases: NotebookCanvasDocumentStore,
): CanvasNotebookWorkspaceFactory {
    fun current(canvasId: CanvasId): NotebookDocumentId {
        val storageId = checkNotNull(canvases.findCanvas(canvasId)) { "No local notebook for this canvas" }
        val metadata = checkNotNull(notebooks.canvasMetadata(storageId)) { "Canvas metadata unavailable" }
        val acl = checkNotNull(metadata.acl) { "Explicit local human authority is required" }
        val human = "user:${CanvasSession.LOCAL_USER_ACTOR_ID}"
        check(acl.canRead(human) && acl.canWrite(human)) { "Local human cannot edit this notebook" }
        check(!notebooks.isReadOnly) { "Local notebook storage is read-only" }
        return checkNotNull(notebooks.read(storageId)) { "Local notebook unavailable" }.id
    }
    return CanvasNotebookWorkspaceFactory(
        resolve = { canvasId ->
            runInterruptible(Dispatchers.IO) { notebooks.withCanvasLock { current(canvasId) } }
        },
        backend = { canvasId ->
            LocalNotebookNoteBackend(notebooks, beforeAccess = { requested ->
                check(current(canvasId) == requested) {
                    "Notebook identity changed; reopen from the canvas. Reference navigation awaits identity correction."
                }
            })
        },
    )
}
