@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.key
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
        assertEquals(start, initial.bgColor)
        assertEquals(initial.bgColor, controller.state.value.bgColor)
        assertEquals(stroke, controller.state.value.elements.single())
        val revision = checkNotNull(session.document.value).revision
        runOnIdle { night.value = !dark }
        waitForIdle()
        val switched = expected ?: if (dark) lightColorScheme().background else darkColorScheme().background
        assertEquals(switched, controller.state.value.bgColor)
        assertEquals(revision, session.document.value?.revision)
        onNodeWithContentDescription("Undo").performClick()
        waitUntil(timeoutMillis = 10_000) { checkNotNull(session.document.value).revision > revision }
        assertTrue(controller.state.value.elements.isEmpty())
        assertEquals(switched, controller.state.value.bgColor)
        onNodeWithContentDescription("Redo").performClick()
        waitForIdle()
        assertEquals(stroke, controller.state.value.elements.single())
        assertEquals(switched, controller.state.value.bgColor)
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
        assertEquals(start, active.value.state.value.bgColor)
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
        runOnIdle { switched.value = true }
        waitForIdle()
        awaitBoard()
        assertEquals(lightColorScheme().background, controller.state.value.bgColor)
        assertEquals(darkColorScheme().background, peer.state.value.bgColor)
        assertTrue(first.sceneJsonOrEmpty().isBlank() && second.sceneJsonOrEmpty().isBlank())
    }

    private fun ComposeUiTest.awaitBoard() {
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasContentDescription("Canvas board")).fetchSemanticsNodes().isNotEmpty() }
    }
}
