package com.letta.mobile.data.canvas.workspace.local

import com.letta.mobile.data.canvas.NotebookDocumentId
import com.letta.mobile.data.canvas.notes.NotebookNoteBackend
import com.letta.mobile.data.canvas.notes.NotebookNoteLoad
import com.letta.mobile.data.canvas.notes.NotebookNoteSave
import com.letta.mobile.data.canvas.notes.NotebookNoteSnapshot
import com.letta.mobile.data.canvas.workspace.DocumentPresentation
import com.letta.mobile.data.canvas.workspace.DocumentWorkspaceProblem
import com.letta.mobile.data.model.CanvasId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CanvasNotebookWorkspaceFactoryTest {
    @Test
    fun gestureResolvesExistingIdentityAndSelfOpenPreservesSharedSession() = runTest {
        val source = LocalEntrySource()
        val workspace = source.create()
        assertEquals(0, source.resolutions)
        assertEquals(0, source.loads)
        assertTrue(workspace.open())
        val original = workspace.controller.state.value.current!!
        assertEquals(source.snapshot.id, original.id)
        assertNull(original.references)
        original.note.edit("keep draft")
        workspace.controller.present(DocumentPresentation.REFERENCES)
        assertTrue(workspace.open())
        assertSame(original, workspace.controller.state.value.current)
        assertEquals("keep draft", original.note.state.value.draft)
        assertEquals(0, source.saves)
        assertFalse(workspace.controller.open(NotebookDocumentId("foreign")))
        assertEquals(DocumentWorkspaceProblem.DENIED, workspace.controller.state.value.problem)
        assertSame(original, workspace.controller.state.value.current)
        assertEquals(1, source.loads, "a foreign request must not reach the notebook backend")
    }

    @Test
    fun closeFromReferencesRetainsPendingDraftUntilExistingBarrierSucceeds() = runTest {
        val source = LocalEntrySource()
        val workspace = source.create()
        assertTrue(workspace.open())
        val original = workspace.controller.state.value.current!!
        original.note.edit("durable draft")
        workspace.controller.present(DocumentPresentation.REFERENCES)
        source.failPersistence = true
        assertFalse(workspace.controller.close())
        assertSame(original, workspace.controller.state.value.current)
        assertEquals(DocumentWorkspaceProblem.SAVE_FAILED, workspace.controller.state.value.problem)
        assertTrue(original.note.state.value.pendingDurability)
        source.failPersistence = false
        assertTrue(original.note.retryPersistence())
        assertTrue(workspace.controller.close())
        assertNull(workspace.controller.state.value.current)
        assertEquals("durable draft", source.snapshot.markdown)
        assertEquals(1, source.saves, "durability retry must not apply Markdown twice")
    }

    @Test
    fun missingMappingAndForeignSnapshotRemainVisibleFailuresWithoutMounting() = runTest {
        val source = LocalEntrySource()
        val workspace = source.create()
        source.identity = null
        assertFalse(workspace.open())
        assertEquals(DocumentWorkspaceProblem.UNAVAILABLE, workspace.controller.state.value.problem)
        assertNull(workspace.controller.state.value.current)
        assertEquals(0, source.loads)
        source.identity = NotebookDocumentId("requested")
        assertFalse(workspace.open())
        assertEquals(DocumentWorkspaceProblem.IDENTITY_MISMATCH, workspace.controller.state.value.problem)
        assertNull(workspace.controller.state.value.current)
        assertTrue(workspace.controller.close(), "an unavailable initial entry must remain dismissible")
    }

    @Test
    fun closeSupersedesSuspendedInitialResolutionWithoutLateMount() = runTest {
        val source = LocalEntrySource()
        val entered = CompletableDeferred<Unit>()
        val workspace = CanvasNotebookWorkspaceFactory(
            resolve = { entered.complete(Unit); awaitCancellation() },
            backend = { source },
        ).create(CanvasId("existing-canvas"))
        val opening = async { workspace.open() }
        entered.await()
        assertTrue(workspace.controller.close())
        assertTrue(opening.isCancelled)
        assertNull(workspace.controller.state.value.current)
        assertEquals(0, source.loads)
    }
}

private class LocalEntrySource : NotebookNoteBackend {
    var snapshot = NotebookNoteSnapshot(NotebookDocumentId("actual-notebook"), "Existing note", "original")
    var identity: NotebookDocumentId? = snapshot.id
    var resolutions = 0
    var loads = 0
    var saves = 0
    var failPersistence = false

    fun create(): CanvasNotebookWorkspace = CanvasNotebookWorkspaceFactory(
        resolve = { resolutions++; identity },
        backend = { this },
    ).create(CanvasId("different-canvas-identity"))

    override suspend fun load(id: NotebookDocumentId): NotebookNoteLoad {
        loads++
        return NotebookNoteLoad.Found(snapshot)
    }

    override suspend fun save(id: NotebookDocumentId, expected: String, replacement: String): NotebookNoteSave {
        assertEquals(snapshot.id, id)
        assertEquals(snapshot.markdown, expected)
        saves++
        snapshot = snapshot.copy(markdown = replacement)
        return if (failPersistence) NotebookNoteSave.PendingDurability(snapshot, "disk unavailable")
        else NotebookNoteSave.Saved(snapshot)
    }

    override suspend fun flush(applied: NotebookNoteSnapshot): NotebookNoteSave =
        if (failPersistence) NotebookNoteSave.PendingDurability(applied, "disk unavailable")
        else NotebookNoteSave.Saved(applied)
}
