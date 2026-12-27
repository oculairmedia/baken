@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.canvas

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSceneDocument
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import ca.oculair.baken.data.model.CanvasId
import kotlin.test.Test
import kotlin.test.assertEquals

class CanvasEditorControlsTest {
    @Test
    fun recentPicksFinishButOnlyValidHexEditsPreview() = runComposeUiTest {
        val recent = RecentColors().apply { remember(Color.Red) }
        val picks = mutableListOf<Pair<Color, Boolean>>()
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalRecentColors provides recent) {
                    // The wheel is as tall as it is wide: unbounded, it would cover the swatches above it.
                    Box(Modifier.width(COLOR_PICKER_WIDTH)) {
                        CanvasColorPicker(Color.Black, StrokePalette, false, { color, done -> picks.add(color to done) }, flat = true)
                    }
                }
            }
        }
        onNodeWithContentDescription("Color recent 1").performClick()
        onNodeWithContentDescription("Hex color").performTextReplacement("invalid")
        onNodeWithContentDescription("Hex color").performTextReplacement("#00ff00")
        runOnIdle { assertEquals(listOf(Color.Red to true, Color.Green to false), picks) }
    }

    @Test
    fun compactUntintedNoteClosesFromItsToolbar() = runComposeUiTest {
        val session = CanvasSession(CanvasId("canvas-a"), InMemoryCanvasDocumentStore())
        val document = CanvasSceneDocument("note-a", "[]")
        var closes = 0
        setContent {
            MaterialTheme { CanvasNoteEditorPanel(session, document, onClose = { closes++ }, compact = true) }
        }
        onNodeWithContentDescription("Note editor").assertExists()
        onNodeWithContentDescription("Close note editor").performClick()
        runOnIdle { assertEquals(1, closes) }
    }
}
