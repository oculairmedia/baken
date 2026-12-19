@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.desktop.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasCreateOptions
import ca.oculair.baken.data.canvas.CanvasOp
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.CanvasSyncTransport
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.ui.canvas.CanvasWorkspace
import io.ak1.drawbox.domain.model.DrawingSerializer
import io.ak1.drawbox.domain.model.Element
import io.ak1.drawbox.domain.model.PayLoad
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/** Text placed on another app arrives as text, not as a caret: it must not open this device's keyboard. */
class CanvasRemoteTextUiTest {
    private class Incoming : CanvasSyncTransport {
        val ops = MutableSharedFlow<CanvasOp>(replay = 8)
        override suspend fun publish(canvasId: CanvasId, op: CanvasOp) = Unit
        override fun subscribe(canvasId: CanvasId): Flow<CanvasOp> = ops
    }

    @Test
    fun emptyTextPlacedElsewhereGetsNoCaretHere() = runComposeUiTest {
        val relay = Incoming()
        val session = runBlocking {
            CanvasSession.create(InMemoryCanvasDocumentStore(), CanvasCreateOptions(title = "Board", initialSceneJson = "", syncTransport = relay))
        }
        val controller = DrawBoxController(Reducer(UseCase()))
        setContent { CanvasWorkspace(session = session, controller = controller) }
        awaitCanvasReady()
        mainClock.advanceTimeBy(3_000)
        waitForIdle()

        val placed = Element.Text(
            id = "remote-text", text = "", fontSize = 24f, color = Color.Black,
            topLeft = Offset(200f, 200f), wrapWidth = 240f, measuredHeight = 32f,
        )
        val scene = DrawingSerializer.serialize(PayLoad(bgColor = Color.White, elements = listOf(placed)))
        runBlocking { relay.ops.emit(CanvasOp.ReplaceSceneOp("remote-1", CanvasSession.LOCAL_USER_ACTOR_ID, 50, scene)) }
        mainClock.advanceTimeBy(3_000)
        waitUntil(timeoutMillis = 5000) { controller.state.value.elements.any { it.id == "remote-text" } }
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        assertTrue(
            onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty(),
            "no text editor should open for text another app placed",
        )
    }
}
