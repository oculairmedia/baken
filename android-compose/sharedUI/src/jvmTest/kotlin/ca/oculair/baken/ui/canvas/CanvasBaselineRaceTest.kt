@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CanvasBaselineRaceTest {
    @Test
    fun undoDuringBaselineSerializationKeepsRedo() = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(InMemoryCanvasDocumentStore()) }
        val controller = DrawBoxController(Reducer(UseCase()))
        val board = mountDraft(session, controller)
        drawStroke(controller, "ink")
        runOnIdle {
            // The board flushes a stroke before it takes a baseline, so the stroke is already a step.
            board.recordPendingInk()
            runBlocking {
                // Capture synchronously; the continuation must return to this event loop after Undo.
                val baseline = async(start = CoroutineStart.UNDISPATCHED) { board.acceptDrawingBaseline() }
                board.undoBoard()
                baseline.await()
            }
            assertEquals("ink", board.ui.acknowledgedDrawing?.elements?.single()?.id)
            assertTrue(controller.state.value.elements.isEmpty())
            board.recordPendingInk()
            assertTrue(board.kept.history.canRedo.value)
            board.redoBoard()
            assertEquals("ink", controller.state.value.elements.single().id)
        }
    }
}
