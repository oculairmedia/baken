@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasCreateOptions
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import io.ak1.drawbox.domain.model.DrawingSerializer
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CanvasEmptyBackgroundTest {
    private val store = InMemoryCanvasDocumentStore()
    private val controller = DrawBoxController(Reducer(UseCase()))

    @Test
    fun firstStrokeInDarkTheme() = strokeHistory(dark = true)

    @Test
    fun firstStrokeInLightTheme() = strokeHistory(dark = false)

    @Test
    fun explicitBackgroundSurvivesHistory() = strokeHistory(
        dark = true,
        scene = """{"bgColor":"#00ff00ff","elements":[]}""",
        expected = Color.Green,
    )

    @Test
    fun savedWhiteStaysWhite() = strokeHistory(true, """{"bgColor":"#ffffffff","elements":[]}""", Color.White)

    @Test
    fun savedWithoutColourStaysWhite() = strokeHistory(true, """{"elements":[]}""", Color.White)

    private fun strokeHistory(dark: Boolean, scene: String = "", expected: Color? = null) = runComposeUiTest {
        val night = mutableStateOf(dark)
        val active = mutableStateOf(controller)
        val scheme = if (dark) darkColorScheme() else lightColorScheme()
        val start = expected ?: scheme.background
        val session = runBlocking { CanvasSession.create(store, CanvasCreateOptions(initialSceneJson = scene)) }
        val opened = mutableStateOf(session)
        setContent {
            MaterialTheme(colorScheme = if (night.value) darkColorScheme() else lightColorScheme()) {
                key(opened.value) { CanvasWorkspace(session = opened.value, controller = active.value) }
            }
        }
        awaitBoard()
        val initial = controller.state.value
        val pen = initial.beginPenStroke()
        pen.add(Offset(10f, 20f), null)
        pen.add(Offset(90f, 80f), null)
        val stroke = checkNotNull(pen.finish("stroke-1"))
        runOnIdle { controller.onIntent(Intent.AddElement(stroke)) }
        waitUntil(timeoutMillis = 10_000) { session.sceneJsonOrEmpty().contains(stroke.id) }
        waitForIdle()
        assertEquals(expected ?: Color.White, initial.bgColor)
        assertEquals(start, controller.exportColor())
        assertEquals(initial.bgColor, controller.state.value.bgColor)
        assertEquals(stroke, controller.state.value.elements.single())
        val revision = checkNotNull(session.document.value).revision
        runOnIdle { night.value = !dark }
        waitForIdle()
        val switched = expected ?: if (dark) lightColorScheme().background else darkColorScheme().background
        assertEquals(switched, controller.exportColor())
        assertEquals(revision, session.document.value?.revision)
        onNodeWithContentDescription("Undo").performClick()
        waitUntil(timeoutMillis = 10_000) { checkNotNull(session.document.value).revision > revision }
        assertTrue(controller.state.value.elements.isEmpty())
        assertEquals(switched, controller.exportColor())
        onNodeWithContentDescription("Redo").performClick()
        waitForIdle()
        assertEquals(stroke, controller.state.value.elements.single())
        assertEquals(switched, controller.exportColor())
        waitUntil(timeoutMillis = 10_000) { checkNotNull(session.document.value).revision >= revision + 2 }
        assertEquals(scene.isBlank(), "_followTheme" in session.sceneJsonOrEmpty())
        val reopened = runBlocking { checkNotNull(CanvasSession.open(store, session.canvasId)) }
        runOnIdle {
            active.value = DrawBoxController(Reducer(UseCase()))
            opened.value = reopened
            night.value = dark
        }
        waitUntil(timeoutMillis = 10_000) { active.value.state.value.elements.size == 1 }
        waitForIdle()
        assertEquals(start, active.value.exportColor())
    }

    @Test
    fun independentClientsFollowTheirOwnThemeWithoutWritingTheBoard() = runComposeUiTest {
        val first = runBlocking { CanvasSession.create(store) }
        val second = runBlocking { checkNotNull(CanvasSession.open(store, first.canvasId)) }
        val peer = DrawBoxController(Reducer(UseCase()))
        val switched = mutableStateOf(false)
        setContent {
            key(switched.value) {
                if (switched.value) {
                    MaterialTheme(colorScheme = darkColorScheme()) { CanvasWorkspace(session = second, controller = peer) }
                } else {
                    MaterialTheme(colorScheme = lightColorScheme()) { CanvasWorkspace(session = first, controller = controller) }
                }
            }
        }
        awaitBoard()
        assertEquals(lightColorScheme().background, controller.exportColor())
        runOnIdle { switched.value = true }
        waitForIdle()
        awaitBoard()
        assertEquals(darkColorScheme().background, peer.exportColor())
        assertTrue(first.sceneJsonOrEmpty().isBlank() && second.sceneJsonOrEmpty().isBlank())
    }

    private fun DrawBoxController.exportColor() = DrawingSerializer.deserialize(exportStandaloneJson()).bgColor

    @Test fun darkSameColour() = choose(true, darkColorScheme().background)
    @Test fun darkWhite() = choose(true, Color.White)
    @Test fun lightSameColour() = choose(false, lightColorScheme().background)
    @Test fun lightWhite() = choose(false, Color.White)

    private fun choose(dark: Boolean, chosen: Color) = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(store) }
        val night = mutableStateOf(dark)
        val opened = mutableStateOf(session)
        lateinit var board: CanvasBoard
        setContent {
            MaterialTheme(colorScheme = if (night.value) darkColorScheme() else lightColorScheme()) {
                key(opened.value) {
                    val current = rememberCanvasBoard(testHost(opened.value))
                    CanvasBoardSessionEffects(current)
                    SideEffect { board = current }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { board.ui.initialLoadDone }
        runOnIdle { board.backgroundActions().onColor(chosen) }
        waitUntil(timeoutMillis = 10_000) { board.kept.history.canUndo.value && !board.ui.followsTheme }
        runOnIdle { board.undoBoard() }
        waitUntil(timeoutMillis = 10_000) { board.ui.followsTheme }
        runOnIdle { night.value = !dark }
        waitForIdle()
        assertEquals(if (dark) lightColorScheme().background else darkColorScheme().background, controller.exportColor())
        runOnIdle { board.redoBoard() }
        waitUntil(timeoutMillis = 10_000) { !board.ui.followsTheme }
        mainClock.advanceTimeBy(1_000L)
        val reopened = runBlocking { checkNotNull(CanvasSession.open(store, session.canvasId)) }
        runOnIdle { opened.value = reopened }
        waitUntil(timeoutMillis = 10_000) { board.session === reopened && board.ui.initialLoadDone }
        assertEquals(chosen, controller.exportColor())
    }

    /** Restoring a version from before or after a background choice restores whether the board follows the theme. */
    @Test
    fun restoredVersionBringsBackItsThemePolicy() = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(store) }
        lateinit var board: CanvasBoard
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val current = rememberCanvasBoard(testHost(session))
                CanvasBoardSessionEffects(current)
                SideEffect { board = current }
            }
        }
        waitUntil(timeoutMillis = 10_000) { board.ui.initialLoadDone }
        for ((scene, follows) in listOf(CanvasThemeScenes.FIXED to false, CanvasThemeScenes.FOLLOWS to true)) {
            val restored = CanvasHistoryRestorer.RestoredSceneState(
                sceneJson = scene, cleanDrawing = scene, elements = emptyList(), message = "restored",
            )
            runOnIdle { board.keepRestoredScene(restored) }
            waitForIdle()
            assertEquals(follows, board.ui.followsTheme)
        }
    }

    private object CanvasThemeScenes {
        const val FIXED = """{"bgColor":"#ffffffff","elements":[]}"""
        const val FOLLOWS = """{"bgColor":"#ffffffff","_followTheme":true,"elements":[]}"""
    }

    private fun testHost(session: CanvasSession) = CanvasWorkspaceHost(
        controller, session, null, null, null, null, null,
        CanvasWorkspaceCallbacks(null, null, null, null),
        CanvasWorkspaceChromeOptions(false, null, CanvasLayout.AUTO, false, 0.dp, null),
    )

    @Test
    fun noWhiteFrameDuringOpenStrokeOrImport() = runComposeUiTest {
        val session = runBlocking { CanvasSession.create(store) }
        val frames = mutableListOf<Color>()
        mainClock.autoAdvance = false
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val board = rememberCanvasBoard(testHost(session))
                CanvasBoardSessionEffects(board)
                if (board.ui.initialLoadDone) {
                    val painted = board.displayState.bgColor
                    SideEffect { frames.add(painted) }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); frames.isNotEmpty() }
        val pen = controller.state.value.beginPenStroke()
        pen.add(Offset.Zero, null)
        pen.add(Offset(20f, 30f), null)
        runOnIdle { controller.onIntent(Intent.AddElement(checkNotNull(pen.finish("first")))) }
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); session.sceneJsonOrEmpty().contains("first") }
        runBlocking { session.saveScene(session.sceneJsonOrEmpty().replace("first", "second")) }
        waitUntil(timeoutMillis = 10_000) {
            mainClock.advanceTimeByFrame()
            controller.state.value.elements.singleOrNull()?.id == "second"
        }
        mainClock.advanceTimeByFrame()
        assertEquals(setOf(darkColorScheme().background), frames.toSet())
    }

    private fun ComposeUiTest.awaitBoard() {
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasContentDescription("Canvas board")).fetchSemanticsNodes().isNotEmpty() }
    }
}
