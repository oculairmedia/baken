@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.data.canvas.CanvasCreateOptions
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.CanvasSessionRegistry
import ca.oculair.baken.data.canvas.NotebookCanvasDocumentStore
import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.data.canvas.library.CanvasBoardSessions
import ca.oculair.baken.data.canvas.notes.LocalNotebookNoteBackend
import ca.oculair.baken.data.canvas.notes.NotebookCanvasIdentity
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.view.RuntimeViewId
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.ui.canvas.boards.ProvideCanvasHostWithBoards
import ca.oculair.baken.ui.canvas.canvasViewerOptionTag
import ca.oculair.baken.ui.canvas.notes.NOTEBOOK_NOTE_VIEWER_ID
import ca.oculair.baken.ui.canvas.notes.notebookCanvasViewers
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShellWorkspaceNoteModuleTest {
    @Test
    fun boardAndShellNoteShareTheDraftAndOneSaveAfterEitherCloses() {
        val path = Files.createTempDirectory("shell-note-")
        try {
            NotebookLocalStore(path, "shell-note-peer").use { notebooks ->
                val store = NotebookCanvasDocumentStore(notebooks)
                val id = CanvasId("shell-note-board")
                runBlocking { CanvasSession.create(store, CanvasCreateOptions(canvasId = id)) }
                val live = CanvasSessionRegistry()
                val boards = CanvasBoardSessions(store, live = live)
                val viewers = notebookCanvasViewers(NotebookCanvasIdentity(notebooks), LocalNotebookNoteBackend(notebooks))
                val showBoard = mutableStateOf(true)
                val showNote = mutableStateOf(true)
                runDesktopComposeUiTest(width = 1800, height = 800) {
                    setContent {
                        val layout = ShellLayoutConfig(version = ShellLayoutConfig.VERSION, lanes = mapOf(
                            ShellLanes.MAIN to listOf(ModuleSlot(ShellViews.PAGE)) +
                                if (showBoard.value) listOf(ModuleSlot(ShellViews.CANVAS, id.value)) else emptyList(),
                            ShellLanes.SIDE to if (showNote.value) {
                                listOf(ModuleSlot(RuntimeViewId("shell.note"), id.value))
                            } else emptyList(),
                        ))
                        ProvideCanvasHostWithBoards(viewers, boards) {
                            LettaShellWorkspace(
                                LettaShellWorkspaceState(
                                    header = ShellWorkspaceHeaderState(title = "Notes"),
                                    navigation = navigation(),
                                    layout = ShellWorkspaceLayout(lanes = layout),
                                ),
                                host(),
                                Modifier,
                            )
                        }
                    }
                    // The board loads off the test clock: click the Note option only once it is laid out.
                    val option = canvasViewerOptionTag(NOTEBOOK_NOTE_VIEWER_ID)
                    waitUntilLaidOut(option)
                    onNodeWithTag(option).performClick()
                    waitUntil(timeoutMillis = Timeout) { onAllNodesWithTag(Markdown).fetchSemanticsNodes().size == 2 }
                    onAllNodesWithTag(Markdown)[1].performTextReplacement("one retained draft")
                    onAllNodesWithTag(Markdown)[0].assertTextContains("one retained draft")
                    runOnIdle {
                        assertTrue(live.get(id) != null)
                        assertEquals(1, boards.holds(id), "note view does not acquire a redundant board session")
                        showBoard.value = false
                    }
                    onNodeWithTag(Markdown).assertTextContains("one retained draft")
                    runOnIdle { showNote.value = false }
                    assertTrue(runBlocking { viewers.prepareClose() })
                    val notebook = runBlocking { NotebookCanvasIdentity(notebooks).notebookOf(id) }!!
                    val saved = runBlocking { LocalNotebookNoteBackend(notebooks).load(notebook) }
                    val found = saved as ca.oculair.baken.data.canvas.notes.NotebookNoteLoad.Found
                    assertEquals("one retained draft", found.snapshot.markdown)
                }
            }
        } finally {
            path.toFile().deleteRecursively()
        }
    }

    private fun ComposeUiTest.waitUntilLaidOut(tag: String) = waitUntil(timeoutMillis = Timeout) {
        val laidOut = onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()
        laidOut != null && laidOut.size.width > 0 && laidOut.size.height > 0
    }

    private fun navigation() = ShellWorkspaceNavigation(
        rail = ca.oculair.baken.ui.shell.rail.ShellLibraryRailState(
            agents = emptyList(), focus = ca.oculair.baken.ui.shell.rail.ShellRailFocus(),
        ),
        panel = ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState(
            agent = ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent(name = "Ada", agentId = "agent-a"),
        ),
    )

    private fun host() = LettaShellWorkspaceHost(
        slots = LettaShellWorkspaceSlots(main = { Box(it) }, agentCard = {}, sidePane = {}, overlays = {}),
        actions = ShellWorkspaceNavigationActions(),
        chrome = ShellWindowChrome.Hoisted {},
        drawer = ShellWorkspaceDrawer(), events = ShellWorkspaceEvents(),
    )

    private companion object {
        const val Markdown = "notebook-note-markdown"
        const val Timeout = 10_000L
    }
}
