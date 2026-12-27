@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import io.ak1.drawbox.domain.model.Intent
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

    @Test fun backgroundAfterPendingStroke() = runComposeUiTest {
        val board = mountDraft(runBlocking { CanvasSession.create(store) })
        val pen = controller.state.value.beginPenStroke()
        pen.add(Offset.Zero, null)
        pen.add(Offset(20f, 30f), null)
        runOnIdle { controller.onIntent(Intent.AddElement(checkNotNull(pen.finish("ink")))) }
        mainClock.advanceTimeByFrame()
        runOnIdle { board.backgroundActions().onColor(Color.Green) }
        mainClock.advanceTimeByFrame()
        runOnIdle { board.undoBoard() }
        assertTrue(board.ui.followsTheme)
        assertEquals("ink", controller.state.value.elements.single().id)
    }

    @Test fun unchangedSceneClearsPreview() = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(store) }
        val board = mountDraft(session)
        val scene = """{"bgColor":"#ffffffff","elements":[]}"""
        runOnIdle { board.ui.followsTheme = true }
        val doc = checkNotNull(session.document.value).copy(sceneJson = scene)
        runBlocking { board.updateBackgroundPolicy(ExternalSyncResult(false, 2L, null), doc) }
        assertEquals(false, board.ui.followsTheme)
    }
}
