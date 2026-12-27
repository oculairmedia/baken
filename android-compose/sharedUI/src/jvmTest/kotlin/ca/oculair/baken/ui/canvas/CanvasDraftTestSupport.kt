@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSession
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController

internal fun ComposeUiTest.mountDraft(session: CanvasSession, controller: DrawBoxController): CanvasBoard {
    lateinit var board: CanvasBoard
    setContent {
        MaterialTheme(colorScheme = darkColorScheme()) {
            val current = rememberCanvasBoard(testHost(session, controller))
            CanvasBoardSessionEffects(current)
            SideEffect { board = current }
        }
    }
    waitUntil(timeoutMillis = 10_000) { board.ui.initialLoadDone }
    mainClock.autoAdvance = false
    return board
}

internal fun testHost(session: CanvasSession, controller: DrawBoxController) = CanvasWorkspaceHost(
    controller, session, null, null, null, null, null,
    CanvasWorkspaceCallbacks(null, null, null, null),
    CanvasWorkspaceChromeOptions(false, null, CanvasLayout.AUTO, false, 0.dp, null),
)

internal fun ComposeUiTest.stroke(controller: DrawBoxController, id: String) {
    val pen = controller.state.value.beginPenStroke()
    pen.add(Offset.Zero, null)
    pen.add(Offset(20f, 30f), null)
    runOnIdle { controller.onIntent(Intent.AddElement(checkNotNull(pen.finish(id)))) }
}

internal fun ComposeUiTest.drawStroke(controller: DrawBoxController, id: String) {
    stroke(controller, id)
    mainClock.advanceTimeByFrame()
}
