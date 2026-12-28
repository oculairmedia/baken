@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.canvas.CanvasCreateOptions
import ca.oculair.baken.data.canvas.CanvasNotebookIdentity
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import ca.oculair.baken.data.canvas.NotebookDocumentId
import ca.oculair.baken.data.canvas.notes.NotebookNoteBackend
import ca.oculair.baken.data.canvas.notes.NotebookNoteLoad
import ca.oculair.baken.data.canvas.notes.NotebookNoteSave
import ca.oculair.baken.data.canvas.notes.NotebookNoteSnapshot
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.ui.canvas.CanvasDocumentViewerHost
import ca.oculair.baken.ui.canvas.notes.notebookCanvasViewers
import ca.oculair.baken.ui.canvas.plugin.ProvideCanvasDocumentViewerRegistry
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.composer.CompanionTestPort
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatCanvasNoteKeyboardTest {
    private fun ComposeUiTest.openNote(keyboard: State<Dp>, initial: String = ""): SemanticsNodeInteraction {
        val port = CompanionTestPort(typing = false)
        val store = StoredNote(initial)
        val registry = notebookCanvasViewers(store, store)
        val session = runBlocking {
            CanvasSession.create(InMemoryCanvasDocumentStore(), CanvasCreateOptions(agentId = "agent", canvasId = store.canvas))
        }
        setContent {
            CompositionLocalProvider(
                LocalReducedMotion provides true,
                LocalChatSurfaceImeInsets provides WindowInsets(bottom = keyboard.value),
            ) {
                MaterialTheme {
                    ProvideLettaHost(LettaHost.Touch) {
                        ChatSurface(
                            port = port,
                            presentation = ChatSurfacePresentation.CanvasFirst,
                            onIntent = {},
                            host = ChatSurfaceHost(openCanvas = {}),
                            modifier = Modifier.size(360.dp, 720.dp),
                            platform = ChatSurfacePlatform(showKeyboardHints = false, topChromeInset = 60.dp),
                            canvas = { _ ->
                                ProvideCanvasDocumentViewerRegistry(registry) {
                                    CanvasDocumentViewerHost(session, chromeTopInset = 60.dp) { _ -> }
                                }
                            },
                        )
                    }
                }
            }
        }
        onNodeWithTag("canvas-viewer-note").performClick()
        return onNodeWithTag("notebook-note-markdown").performClick()
    }

    @Test
    fun firstKeyboardOpenKeepsExistingNoteCursorVisibleWithoutTyping() = runComposeUiTest {
        val keyboard = mutableStateOf(0.dp)
        val draft = "\n".repeat(32) + "MMMMMMMMMMMMMMMM"
        val field = openNote(keyboard, draft)
        field.performTextInputSelection(TextRange(draft.length))
        field.assertIsFocused()
        field.assertLastLineVisible()
        runOnIdle { keyboard.value = 300.dp }
        assertTrue(field.getUnclippedBoundsInRoot().bottom <= 420.dp)
        field.assertLastLineVisible()
    }

    @Test
    fun noteUsesPageKeyboardLiftOnceAndFollowsTyping() = runComposeUiTest {
        val keyboard = mutableStateOf(0.dp)
        val field = openNote(keyboard)
        val original = field.getUnclippedBoundsInRoot()
        runOnIdle { keyboard.value = 300.dp }
        val raised = field.getUnclippedBoundsInRoot()
        assertTrue(raised.bottom <= 420.dp && raised.bottom > 380.dp, "above keyboard exactly once: $raised")
        field.performTextInput("\n".repeat(32) + "MMMMMMMMMMMMMMMM")
        field.assertLastLineVisible()
        runOnIdle { keyboard.value = 0.dp }
        assertEquals(original.bottom, field.getUnclippedBoundsInRoot().bottom)
        runOnIdle { keyboard.value = 300.dp }
        field.assertLastLineVisible()
    }

    // The only ink away from the left edge is the cursor line, not the blinking caret.
    private fun SemanticsNodeInteraction.assertLastLineVisible() {
        val pixels = captureToImage().toPixelMap()
        val background = pixels[pixels.width / 2, pixels.height / 2]
        val ink = (pixels.height * 2 / 3 until pixels.height).any { y ->
            (pixels.width / 5 until pixels.width / 3).any { x -> pixels[x, y] != background }
        }
        assertTrue(ink, "the final nonblank line must be visible near the foot of the editor")
    }

    private class StoredNote(private val initial: String) : CanvasNotebookIdentity, NotebookNoteBackend {
        val canvas = CanvasId("keyboard-test")
        private val id = NotebookDocumentId("00112233445566778899aabbccddeeff")
        override suspend fun notebookOf(canvasId: CanvasId) = id
        override suspend fun canvasOf(notebook: NotebookDocumentId) = canvas
        override suspend fun load(id: NotebookDocumentId) = NotebookNoteLoad.Found(NotebookNoteSnapshot(id, "Plan", initial))
        override suspend fun save(id: NotebookDocumentId, expected: String, replacement: String) =
            NotebookNoteSave.Saved(NotebookNoteSnapshot(id, "Plan", replacement))
        override suspend fun flush(applied: NotebookNoteSnapshot) = NotebookNoteSave.Saved(applied)
    }
}
