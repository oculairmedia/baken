@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.desktop.canvas

import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.model.CanvasNoteId
import ca.oculair.baken.ui.canvas.BlockButtons
import ca.oculair.baken.ui.canvas.CanvasBlockEditor
import ca.oculair.baken.ui.canvas.NoteToolbar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The hoisted toolbar converts the caret's block and the change reaches the session at once. */
class CanvasBlockEditorToolbarTest {
    @Test
    fun blockTypeFromTheHoistedBarConvertsAndPersistsImmediately() = runComposeUiTest {
        val store = ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore()
        val session = kotlinx.coroutines.runBlocking {
            ca.oculair.baken.data.canvas.CanvasSession.create(store, ca.oculair.baken.data.canvas.CanvasCreateOptions(title = "p"))
        }
        kotlinx.coroutines.runBlocking { session.setDocument(CanvasNoteId("n"), "") }
        var toolbar: NoteToolbar? = null
        setContent {
            CanvasBlockEditor(session = session, documentId = "n", storedJson = "", active = true, onToolbar = { toolbar = it })
        }
        waitForIdle()
        assertEquals(listOf("paragraph"), toolbar!!.holder.state.blocks.map { it.type.typeId }, "a fresh note has one paragraph to type into")

        runOnUiThread { toolbar!!.apply(BlockButtons.first { it.label == "To-do" }) }
        waitForIdle()
        assertEquals(listOf("todo"), toolbar!!.holder.state.blocks.map { it.type.typeId })
        waitUntil(timeoutMillis = 3000) { session.documents().single().json.contains("\"todo\"") }

        runOnUiThread { toolbar!!.apply(BlockButtons.first { it.label == "Divider" }) }
        waitForIdle()
        // The editor follows a divider with a paragraph so the caret has somewhere to land.
        assertEquals(listOf("todo", "divider", "paragraph"), toolbar!!.holder.state.blocks.map { it.type.typeId })
        waitUntil(timeoutMillis = 3000) { session.documents().single().json.contains("\"divider\"") }
        assertTrue(session.documents().single().json.contains("\"todo\""))
    }
}
