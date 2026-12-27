@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import ca.oculair.baken.data.model.CanvasNoteId
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import ca.oculair.baken.data.canvas.CanvasDocument
import ca.oculair.baken.data.canvas.CanvasDocumentStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RapidBoardHistoryTest {
    private val store = InMemoryCanvasDocumentStore()
    private val controller = DrawBoxController(Reducer(UseCase()))

    private fun ComposeUiTest.until(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); condition() }
    }

    private fun ids() = controller.state.value.elements.map { it.id }

    @Test
    fun noteBetweenStrokes() = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(store) }
        val board = mountDraft(session, controller)
        drawStroke(controller, "first")
        val saved = board.scope.async { board.flushDrawing() }
        until { saved.isCompleted }
        val note = board.scope.async {
            board.recordingDocuments("added note") { session.setDocument(CanvasNoteId("note"), "") }
        }
        until { note.isCompleted && session.documents().size == 1 }
        drawStroke(controller, "second")
        val last = board.scope.async { board.flushDrawing() }
        until { last.isCompleted }
        runOnIdle { board.undoBoard() }
        mainClock.advanceTimeByFrame()
        runOnIdle { board.undoBoard() }
        until { session.documents().isEmpty() }
        assertEquals(listOf("first"), ids())
        runOnIdle { board.redoBoard() }
        until { session.documents().size == 1 }
        runOnIdle { board.redoBoard() }
        assertEquals(listOf("first", "second"), ids())
    }

    @Test
    fun newStrokeBranchesFromUnsavedUndo() = runComposeUiTest {
        val board = mountDraft(runBlocking { CanvasSession.create(store) }, controller)
        drawStroke(controller, "old")
        runOnIdle { board.undoBoard() }
        assertTrue(ids().isEmpty())
        drawStroke(controller, "new")
        assertTrue(!board.kept.history.canRedo.value)
        runOnIdle { board.undoBoard() }
        assertTrue(ids().isEmpty())
        runOnIdle { board.redoBoard() }
        assertEquals(listOf("new"), ids())
    }

    @Test
    fun undoWhileSavingCannotMoveHistoryBack() = runComposeUiTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controlled = object : CanvasDocumentStore by store {
            override suspend fun upsert(doc: CanvasDocument) {
                if ("second" in doc.sceneJson) {
                    started.complete(Unit)
                    release.await()
                }
                store.upsert(doc)
            }
        }
        val board = mountDraft(runBlocking { CanvasSession.create(controlled) }, controller)
        drawStroke(controller, "first")
        val first = board.scope.async { board.flushDrawing() }
        until { first.isCompleted }
        drawStroke(controller, "second")
        val saving = board.scope.async { board.flushDrawing() }
        until { started.isCompleted }
        runOnIdle { board.undoBoard() }
        assertEquals(listOf("first"), ids())
        release.complete(Unit)
        until { saving.isCompleted }
        assertTrue(board.kept.history.canRedo.value)
        runOnIdle { board.undoBoard() }
        assertTrue(ids().isEmpty())
        runOnIdle { board.redoBoard(); board.redoBoard() }
        assertEquals(listOf("first", "second"), ids())
    }
}
