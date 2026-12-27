@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.ui.graphics.Color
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

class HeldDrawingHistoryTest {
    private val store = InMemoryCanvasDocumentStore()
    private val controller = DrawBoxController(Reducer(UseCase()))

    @Test fun twoStrokes() = held(false)
    @Test fun choiceBetweenStrokes() = held(true)

    private fun held(choice: Boolean) = runComposeUiTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controlled = object : CanvasDocumentStore by store {
            override suspend fun upsert(doc: CanvasDocument) {
                if (doc.sceneJson.isNotBlank()) {
                    started.complete(Unit)
                    release.await()
                }
                store.upsert(doc)
            }
        }
        val board = mountDraft(runBlocking { CanvasSession.create(controlled) }, controller)
        drawStroke(controller, "first")
        val saving = board.scope.async { board.flushDrawing() }
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); started.isCompleted }
        if (choice) runOnIdle { board.backgroundActions().onColor(Color.Green) }
        drawStroke(controller, "second")
        release.complete(Unit)
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); saving.isCompleted }
        assertTrue(runBlocking { saving.await() })
        fun step(redo: Boolean, count: Int, follows: Boolean) {
            runOnIdle { if (redo) board.redoBoard() else board.undoBoard() }
            mainClock.advanceTimeByFrame()
            assertEquals(count, controller.state.value.elements.size)
            assertEquals(follows, board.ui.followsTheme)
        }
        step(false, 1, !choice)
        if (choice) step(false, 1, true)
        assertTrue(board.kept.history.canUndo.value)
        step(false, 0, true)
        step(true, 1, true)
        if (choice) step(true, 1, false)
        step(true, 2, !choice)
    }
}
