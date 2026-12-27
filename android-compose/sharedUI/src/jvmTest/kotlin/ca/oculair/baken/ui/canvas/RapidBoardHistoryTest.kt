@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import ca.oculair.baken.data.model.CanvasNoteId
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import io.ak1.drawbox.domain.model.Intent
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

    private fun ComposeUiTest.mountDraft(session: CanvasSession): CanvasBoard {
        lateinit var board: CanvasBoard
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val current = rememberCanvasBoard(testHost(session))
                CanvasBoardSessionEffects(current)
                SideEffect { board = current }
            }
        }
        waitUntil(timeoutMillis = 10_000) { board.ui.initialLoadDone }
        mainClock.autoAdvance = false
        return board
    }

    private fun testHost(session: CanvasSession) = CanvasWorkspaceHost(
        controller, session, null, null, null, null, null,
        CanvasWorkspaceCallbacks(null, null, null, null),
        CanvasWorkspaceChromeOptions(false, null, CanvasLayout.AUTO, false, 0.dp, null),
    )

    private fun ComposeUiTest.stroke(id: String) {
        val pen = controller.state.value.beginPenStroke()
        pen.add(Offset.Zero, null)
        pen.add(Offset(20f, 30f), null)
        runOnIdle { controller.onIntent(Intent.AddElement(checkNotNull(pen.finish(id)))) }
        mainClock.advanceTimeByFrame()
    }

    private fun ComposeUiTest.until(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); condition() }
    }

    private fun ids() = controller.state.value.elements.map { it.id }

    @Test
    fun noteBetweenStrokes() = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(store) }
        val board = mountDraft(session)
        stroke("first")
        val saved = board.scope.async { board.flushDrawing() }
        until { saved.isCompleted }
        val note = board.scope.async {
            board.recordingDocuments("added note") { session.setDocument(CanvasNoteId("note"), "") }
        }
        until { note.isCompleted && session.documents().size == 1 }
        stroke("second")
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
        val board = mountDraft(runBlocking { CanvasSession.create(store) })
        stroke("old")
        runOnIdle { board.undoBoard() }
        assertTrue(ids().isEmpty())
        stroke("new")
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
        val board = mountDraft(runBlocking { CanvasSession.create(controlled) })
        stroke("first")
        val first = board.scope.async { board.flushDrawing() }
        until { first.isCompleted }
        stroke("second")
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
