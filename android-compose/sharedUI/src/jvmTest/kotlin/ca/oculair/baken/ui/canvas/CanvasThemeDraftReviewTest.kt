@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CanvasThemeDraftReviewTest {
    private val store = InMemoryCanvasDocumentStore()
    private val controller = DrawBoxController(Reducer(UseCase()))

    @Test fun backgroundAfterPendingStroke() = runComposeUiTest {
        val board = mountDraft(runBlocking { CanvasSession.create(store) }, controller)
        stroke(controller, "ink")
        mainClock.advanceTimeByFrame()
        runOnIdle { board.backgroundActions().onColor(Color.Green) }
        mainClock.advanceTimeByFrame()
        runOnIdle { board.undoBoard() }
        assertTrue(board.ui.followsTheme)
        assertEquals("ink", controller.state.value.elements.single().id)
    }

    @Test fun unchangedSceneClearsPreview() = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(store) }
        val board = mountDraft(session, controller)
        val scene = """{"bgColor":"#ffffffff","elements":[]}"""
        runOnIdle { board.ui.followsTheme = true }
        val doc = checkNotNull(session.document.value).copy(sceneJson = scene)
        runBlocking { board.updateBackgroundPolicy(ExternalSyncResult(false, 2L, null), doc) }
        assertEquals(false, board.ui.followsTheme)
    }
}
