@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.markdown

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals

/** Exercise the actual loading slot and semantics without a network or an Android device. */
class ReplyImageUiTest {
    @Test
    fun retryKeepsHeightAndAnnouncesAlt() = runComposeUiTest {
        val result = CompletableDeferred<Unit>()
        var requests = 0
        val loader = ReplyImageLoader {
            requests++
            result.await()
            if (requests == 1) null else ColorPainter(Color.Blue)
        }
        setContent {
            MaterialTheme {
                Box(Modifier.testTag("slot")) {
                    ReplyImage(ReplyPart.Picture("neutral", "https://example.org/image"), loader)
                }
            }
        }
        val slot = onNodeWithTag("slot")
        assertEquals(88.dp, slot.getUnclippedBoundsInRoot().height)
        result.complete(Unit)
        waitForIdle()
        assertEquals(88.dp, slot.getUnclippedBoundsInRoot().height)
        assertEquals(1, requests)
        onNodeWithText("Retry").performClick()
        onNodeWithContentDescription("neutral").assertExists()
        assertEquals(2, requests)
        assertEquals(88.dp, slot.getUnclippedBoundsInRoot().height)
    }
}
