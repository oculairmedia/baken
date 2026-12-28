@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas.notes

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.DpSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.assertIsFocused
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewer
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import ca.oculair.baken.ui.canvas.LocalCanvasImeInsets
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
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
import ca.oculair.baken.ui.canvas.canvasViewerOptionTag
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerId
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry
import ca.oculair.baken.ui.canvas.plugin.ProvideCanvasDocumentViewerRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The note view of a canvas (letta-mobile-n2stx.2.1, B3): it edits the canvas's own notebook, and
 * leaving it saves the draft first and stays put while the save cannot land.
 */
class NotebookNoteViewerTest {
    @Test
    fun undoAndRedoSaveTheVisibleDraft() {
        for (redo in listOf(false, true)) runComposeUiTest {
            val backend = ViewerTestBackend()
            val field = undoLastEdit(backend)
            if (redo) field.performKeyInput {
                withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.Z) } }
            }
            val expected = if (redo) "first!" else "first"
            field.assertTextContains(expected)
            onNodeWithText("Save").performClick()
            runOnIdle { assertEquals(expected, backend.source.markdown) }
        }
    }

    @Test
    fun switchingImmediatelyAfterUndoKeepsTheVisibleDraft() = runComposeUiTest {
        val backend = ViewerTestBackend()
        undoLastEdit(backend)
        onNodeWithTag(canvasViewerOptionTag(CanvasDocumentViewerId.CANVAS)).performClick()
        onNodeWithTag(BOARD).assertExists()
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).assertTextContains("first")
        runOnIdle { assertEquals("first", backend.source.markdown) }
    }

    @Test
    fun discardClearsUndoHistory() = runComposeUiTest {
        val backend = ViewerTestBackend()
        val field = undoLastEdit(backend)
        onNodeWithText("Discard draft and reload").performClick()
        field.performClick().undoEdit()
        field.assertTextContains("original")
        onNodeWithText("No unsaved changes").assertExists()
    }

    private fun ComposeUiTest.undoLastEdit(backend: ViewerTestBackend): SemanticsNodeInteraction {
        mount(backend, FixedIdentity(NOTEBOOK), layout = TestLayout(LettaHost.Pointer))
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        val field = onNodeWithTag(MARKDOWN)
        field.performClick()
        field.performTextReplacement("first")
        field.performTextInput("!")
        field.assertTextContains("first!").undoEdit()
        return field
    }

    private fun SemanticsNodeInteraction.undoEdit() = performKeyInput {
        withKeyDown(Key.CtrlLeft) { pressKey(Key.Z) }
    }

    @Test
    fun compactViewersReserveChromeAndKeyboard() = runComposeUiTest {
        val keyboard = mutableStateOf(false)
        mount(ViewerTestBackend(), FixedIdentity(NOTEBOOK), layout = TestLayout(LettaHost.Touch, PHONE, keyboard))
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).assertTextContains("original").performTextReplacement("kept")
        for (open in listOf(false, true)) {
            runOnIdle { keyboard.value = open }
            val tabs = onNodeWithTag("canvas-viewer-toggle").getUnclippedBoundsInRoot()
            val bar = onNodeWithTag("note-bar").getUnclippedBoundsInRoot()
            val field = onNodeWithTag(MARKDOWN).getUnclippedBoundsInRoot()
            assertTrue(tabs.top >= 88.dp && tabs.bottom <= bar.top)
            assertTrue(bar.bottom <= field.top && field.height > 0.dp)
            assertTrue(field.bottom <= (if (open) 400.dp else 640.dp))
        }
        onNodeWithTag("note-back").performClick()
        onNodeWithTag(BOARD).assertExists()
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).assertTextContains("kept")
        onNodeWithTag(canvasViewerOptionTag(CanvasDocumentViewerId.TEXT)).performClick()
        val text = onNodeWithTag("canvas-text-viewer-content").getUnclippedBoundsInRoot()
        assertTrue(text.top >= onNodeWithTag("canvas-viewer-toggle").getUnclippedBoundsInRoot().bottom)
    }

    @Test
    fun missingSnapshotRetriesIntoAnEditableEmptyNote() {
        for ((host, size) in listOf(LettaHost.Touch to PHONE, LettaHost.Pointer to WIDE)) {
            runComposeUiTest {
                val backend = ViewerTestBackend().apply { missing = true }
                mount(backend, FixedIdentity(NOTEBOOK), layout = TestLayout(host, size))
                onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
                onNodeWithTag(NOTEBOOK_NOTE_FAILED_TAG).assertExists()
                onNodeWithTag(MARKDOWN).assertDoesNotExist()
                runOnIdle {
                    backend.missing = false
                    backend.source = backend.source.copy(markdown = "")
                }
                onNodeWithText("Retry").performClick()
                onNodeWithTag(MARKDOWN).performTextReplacement("first")
                onNodeWithTag(MARKDOWN).assertTextContains("first")
            }
        }
    }

    @Test
    fun wideViewersKeepFloatingTabsAndLabeledEditor() {
        for (host in listOf(LettaHost.Pointer, LettaHost.Touch)) {
            runComposeUiTest {
                mount(ViewerTestBackend(), FixedIdentity(NOTEBOOK), layout = TestLayout(host))
                onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
                onNodeWithTag("note-bar").assertDoesNotExist()
                val tabs = onNodeWithTag("canvas-viewer-toggle").getUnclippedBoundsInRoot()
                val title = onNodeWithText("Plan").getUnclippedBoundsInRoot()
                val label = onNodeWithText("Markdown", useUnmergedTree = true).getUnclippedBoundsInRoot()
                val field = onNodeWithTag(MARKDOWN).assertTextContains("original").getUnclippedBoundsInRoot()
                assertTrue(title.bottom <= tabs.top && tabs.bottom < field.bottom)
                assertTrue(title.bottom <= label.top && field.top <= label.bottom && label.bottom < field.bottom)
            }
        }
    }

    @Test
    fun theNoteViewEditsTheCanvasNotebook() = runComposeUiTest {
        val backend = ViewerTestBackend()
        mount(backend, identity = FixedIdentity(NOTEBOOK))
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()

        onNodeWithTag(MARKDOWN).assertTextContains("original")
        runOnIdle { assertEquals(listOf(NOTEBOOK), backend.loaded.distinct()) }
    }

    @Test
    fun aCanvasWithoutANotebookSaysSo() = runComposeUiTest {
        mount(ViewerTestBackend(), identity = FixedIdentity(null))
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()

        onNodeWithTag(NOTEBOOK_NOTE_MISSING_TAG).assertExists()
    }

    @Test
    fun leavingTheNoteSavesTheDraftBeforeTheBoardShows() = runComposeUiTest {
        val backend = ViewerTestBackend()
        mount(backend, identity = FixedIdentity(NOTEBOOK))
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).performTextReplacement("typed before switching")
        val release = CompletableDeferred<Unit>()
        runOnIdle { backend.saveRelease = release }

        onNodeWithTag(canvasViewerOptionTag(CanvasDocumentViewerId.CANVAS)).performClick()
        waitUntil(timeoutMillis = TIMEOUT_MILLIS) { backend.saveEntered.isCompleted }
        onNodeWithTag(BOARD).assertDoesNotExist()
        onNodeWithTag(MARKDOWN).assertExists()

        runOnIdle { release.complete(Unit) }
        waitUntil(timeoutMillis = TIMEOUT_MILLIS) { onAllNodesWithTag(BOARD).fetchSemanticsNodes().isNotEmpty() }
        runOnIdle { assertEquals("typed before switching", backend.source.markdown) }
    }

    @Test
    fun aLookupThatFailsOffersARetry() = runComposeUiTest {
        val identity = FlakyIdentity(NOTEBOOK)
        mount(ViewerTestBackend(), identity)
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()

        onNodeWithTag(NOTEBOOK_NOTE_FAILED_TAG).assertExists()
        runOnIdle { identity.failing = false }
        onNodeWithText("Retry").performClick()
        onNodeWithTag(MARKDOWN).assertTextContains("original")
    }

    @Test
    fun aDraftSurvivesItsViewBeingUnmounted() = runComposeUiTest {
        val backend = ViewerTestBackend()
        val shown = mutableStateOf(true)
        mount(backend, identity = FixedIdentity(NOTEBOOK), shown = shown)
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).performTextReplacement("unsaved thought")

        runOnIdle { shown.value = false }
        onNodeWithTag(MARKDOWN).assertDoesNotExist()
        runOnIdle { shown.value = true }
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()

        onNodeWithTag(MARKDOWN).assertTextContains("unsaved thought")
        runOnIdle { assertEquals("original", backend.source.markdown) }
    }

    @Test
    fun aDraftThatCannotSaveKeepsTheNoteOnShow() = runComposeUiTest {
        val backend = ViewerTestBackend()
        mount(backend, identity = FixedIdentity(NOTEBOOK))
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).assertTextContains("original")
        onNodeWithTag(MARKDOWN).performTextReplacement("mine")
        runOnIdle { backend.source = backend.source.copy(markdown = "changed elsewhere") }

        onNodeWithTag(canvasViewerOptionTag(CanvasDocumentViewerId.CANVAS)).performClick()

        onNodeWithTag(MARKDOWN).assertExists()
        onNodeWithTag(BOARD).assertDoesNotExist()
        runOnIdle { assertEquals("changed elsewhere", backend.source.markdown) }
    }

    @Test
    fun aNoteThatNeverLoadedLetsThePersonLeave() = runComposeUiTest {
        val backend = ViewerTestBackend().apply { source = source.copy(id = NotebookDocumentId("ffeeddccbbaa99887766554433221100")) }
        mount(backend, identity = FixedIdentity(NOTEBOOK))
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        waitUntil(timeoutMillis = TIMEOUT_MILLIS) { backend.loaded.isNotEmpty() }

        onNodeWithTag(canvasViewerOptionTag(CanvasDocumentViewerId.CANVAS)).performClick()

        onNodeWithTag(BOARD).assertExists()
    }

    @Test
    fun quittingSavesADraftThatIsNoLongerOnShow() = runComposeUiTest {
        val backend = ViewerTestBackend()
        val shown = mutableStateOf(true)
        val registry = mount(backend, identity = FixedIdentity(NOTEBOOK), shown = shown)
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).performTextReplacement("written, then the pane closed")
        runOnIdle { shown.value = false }
        onNodeWithTag(MARKDOWN).assertDoesNotExist()

        assertTrue(runBlocking { registry.prepareClose() })
        assertEquals("written, then the pane closed", backend.source.markdown)
    }

    @Test
    fun aRetainedDraftThatCannotSaveHoldsTheQuit() = runComposeUiTest {
        val backend = ViewerTestBackend()
        val shown = mutableStateOf(true)
        val registry = mount(backend, identity = FixedIdentity(NOTEBOOK), shown = shown)
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).assertTextContains("original")
        onNodeWithTag(MARKDOWN).performTextReplacement("mine")
        runOnIdle { shown.value = false }
        runOnIdle { backend.source = backend.source.copy(markdown = "changed elsewhere") }

        assertFalse(runBlocking { registry.prepareClose() })
        assertEquals("changed elsewhere", backend.source.markdown)
    }

    @Test
    fun aCleanNoteIsReleasedWithItsView() = runComposeUiTest {
        val backend = ViewerTestBackend()
        val shown = mutableStateOf(true)
        mount(backend, identity = FixedIdentity(NOTEBOOK), shown = shown)
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).assertTextContains("original")
        val loadsWhileShown = runOnIdle { backend.loaded.size }

        runOnIdle { shown.value = false }
        runOnIdle { backend.source = backend.source.copy(markdown = "edited elsewhere") }
        runOnIdle { shown.value = true }
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()

        onNodeWithTag(MARKDOWN).assertTextContains("edited elsewhere")
        runOnIdle { assertTrue(backend.loaded.size > loadsWhileShown) }
    }

    @Test
    fun resizingKeepsFocusedDraftAndViewerMounted() = runComposeUiTest {
        val layout = TestLayout(LettaHost.Touch, PHONE)
        mount(ViewerTestBackend(), FixedIdentity(NOTEBOOK), layout = layout)
        onNodeWithTag(canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)).performClick()
        onNodeWithTag(MARKDOWN).performClick().performTextReplacement("still editing")
        onNodeWithTag(MARKDOWN).assertIsFocused()
        for (size in listOf(WIDE, PHONE)) {
            runOnIdle { layout.size.value = size }
            val bar = onNodeWithTag("note-bar")
            if (size == PHONE) bar.assertExists() else bar.assertDoesNotExist()
            runOnIdle { assertEquals(0, layout.disposals) }
            onNodeWithTag(MARKDOWN).assertIsFocused().assertTextContains("still editing")
        }
        onNodeWithTag("note-back").performClick()
        onNodeWithTag(BOARD).assertExists()
        runOnIdle { assertEquals(1, layout.disposals) }
    }

    private class TestLayout(
        val host: LettaHost,
        initialSize: DpSize = WIDE,
        val keyboard: MutableState<Boolean> = mutableStateOf(false),
    ) {
        val size = mutableStateOf(initialSize)
        var disposals = 0

        fun probe(note: CanvasDocumentViewer) = CanvasDocumentViewer(
            id = note.id,
            label = note.label,
            render = { context, modifier ->
                DisposableEffect(Unit) { onDispose { disposals++ } }
                note.render(context, modifier)
            },
            prepareClose = note.prepareClose,
        )
    }

    private fun ComposeUiTest.mount(
        backend: ViewerTestBackend,
        identity: CanvasNotebookIdentity,
        shown: MutableState<Boolean> = mutableStateOf(true),
        layout: TestLayout? = null,
    ): CanvasDocumentViewerRegistry {
        val session = runBlocking {
            CanvasSession.create(
                store = InMemoryCanvasDocumentStore(),
                options = CanvasCreateOptions(agentId = "agent-1", canvasId = CANVAS, initialSceneJson = """{"elements":[]}"""),
            )
        }
        val note = notebookNoteViewer(identity, backend)
        val registry = CanvasDocumentViewerRegistry().also { it.register(layout?.probe(note) ?: note) }
        setContent {
            MaterialTheme {
                ProvideCanvasDocumentViewerRegistry(registry) {
                    if (layout == null) {
                        if (shown.value) CanvasDocumentViewerHost(session, Modifier.fillMaxSize()) { Text("Board", it.testTag(BOARD)) }
                    } else CompositionLocalProvider(
                        LocalLettaHost provides layout.host,
                        LocalCanvasImeInsets provides WindowInsets(top = 28.dp, bottom = if (layout.keyboard.value) 240.dp else 0.dp),
                    ) {
                        val size = layout.size.value
                        val header = if (size == PHONE) 60.dp else 0.dp
                        if (shown.value) CanvasDocumentViewerHost(session, Modifier.size(size), chromeTopInset = header) {
                            Text("Board", it.testTag(BOARD))
                        }
                    }
                }
            }
        }
        return registry
    }

    private class FixedIdentity(private val notebook: NotebookDocumentId?) : CanvasNotebookIdentity {
        override suspend fun notebookOf(canvasId: CanvasId): NotebookDocumentId? = notebook.takeIf { canvasId == CANVAS }
        override suspend fun canvasOf(notebook: NotebookDocumentId): CanvasId? = CANVAS.takeIf { notebook == this.notebook }
    }

    private class FlakyIdentity(private val notebook: NotebookDocumentId) : CanvasNotebookIdentity {
        var failing = true
        override suspend fun notebookOf(canvasId: CanvasId): NotebookDocumentId? =
            if (failing) error("notebook store unavailable") else notebook
        override suspend fun canvasOf(notebook: NotebookDocumentId): CanvasId? = null
    }

    private class ViewerTestBackend : NotebookNoteBackend {
        var missing = false
        var source = NotebookNoteSnapshot(NOTEBOOK, "Plan", "original")
        val loaded = mutableListOf<NotebookDocumentId>()
        val saveEntered = CompletableDeferred<Unit>()
        var saveRelease: CompletableDeferred<Unit>? = null

        override suspend fun load(id: NotebookDocumentId): NotebookNoteLoad {
            loaded += id
            return if (!missing && id == source.id) NotebookNoteLoad.Found(source) else NotebookNoteLoad.NotFound
        }

        override suspend fun save(id: NotebookDocumentId, expected: String, replacement: String): NotebookNoteSave {
            saveEntered.complete(Unit)
            saveRelease?.await()
            if (source.markdown != expected) return NotebookNoteSave.Conflict(source)
            source = source.copy(markdown = replacement)
            return NotebookNoteSave.Saved(source)
        }

        override suspend fun flush(applied: NotebookNoteSnapshot): NotebookNoteSave = NotebookNoteSave.Saved(applied)
    }

    private companion object {
        val PHONE = DpSize(360.dp, 640.dp)
        val WIDE = DpSize(1000.dp, 700.dp)
        val CANVAS = CanvasId("canvas-note-viewer-test")
        val NOTEBOOK = NotebookDocumentId("00112233445566778899aabbccddeeff")
        const val MARKDOWN = "notebook-note-markdown"
        const val BOARD = "note-viewer-board"
        const val TIMEOUT_MILLIS = 10_000L
    }
}
