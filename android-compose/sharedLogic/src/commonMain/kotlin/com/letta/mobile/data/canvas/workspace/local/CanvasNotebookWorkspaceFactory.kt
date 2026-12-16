package com.letta.mobile.data.canvas.workspace.local

import com.letta.mobile.data.canvas.NotebookDocumentId
import com.letta.mobile.data.canvas.notes.NotebookNoteBackend
import com.letta.mobile.data.canvas.notes.NotebookNoteSession
import com.letta.mobile.data.canvas.workspace.DocumentWorkspaceController
import com.letta.mobile.data.canvas.workspace.DocumentWorkspaceOpen
import com.letta.mobile.data.canvas.workspace.DocumentWorkspaceSessions
import com.letta.mobile.data.model.CanvasId

/**
 * Current-canvas entry over a trusted identity resolver and an access-checked notebook backend.
 * Hosts supply storage; session ownership and every durable transition remain in the controller.
 * There is no selector or arbitrary reference resolution here: only the canvas's current notebook.
 */
class CanvasNotebookWorkspaceFactory(
    private val resolve: suspend (CanvasId) -> NotebookDocumentId?,
    private val backend: (CanvasId) -> NotebookNoteBackend,
) {
    /** Allocate an owner for one mounted canvas; allocation performs no reads or creations. */
    fun create(canvasId: CanvasId): CanvasNotebookWorkspace {
        val notes = backend(canvasId)
        val currentIdentity: suspend () -> NotebookDocumentId? = { resolve(canvasId) }
        val controller = DocumentWorkspaceController { requested ->
            if (requested != currentIdentity()) {
                DocumentWorkspaceOpen.Denied
            } else {
                DocumentWorkspaceOpen.Opened(DocumentWorkspaceSessions(NotebookNoteSession(requested, notes), null))
            }
        }
        return CanvasNotebookWorkspace(controller, currentIdentity)
    }
}

/** A current-document entry retaining the existing shared controller and its live editor session. */
class CanvasNotebookWorkspace internal constructor(
    /** Owns presentation, authorization, draft replacement and the prepare-close barrier. */
    val controller: DocumentWorkspaceController,
    private val resolve: suspend () -> NotebookDocumentId?,
) {
    /** Resolve afresh on the user's open gesture; unavailable/denied entry remains visible in state. */
    suspend fun open(): Boolean = controller.openResolved(resolve)
}
