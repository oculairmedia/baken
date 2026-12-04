@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.model.MessageContentPart
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.LocalLettaHost
import com.letta.mobile.ui.theme.LocalReducedMotion
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The staged images are a carousel: every one is reachable, each keeps its remove button, a pointer gets arrows. */
class ComposerAttachmentCarouselUiTest {
    private val images = List(5) { index -> png(900, 560, Color(60 + index * 40, 120, 220 - index * 30)) }

    @Test
    fun aPointerCarouselHasArrowsAnIndicatorAndRemovesTheRightImage() = runDesktopComposeUiTest(width = 700, height = 300) {
        val removed = mutableListOf<Int>()
        setContent {
            CompositionLocalProvider(LocalLettaHost provides LettaHost.Pointer, LocalReducedMotion provides true) {
                MaterialTheme { Box(Modifier.width(420.dp)) { ComposerAttachmentStrip(images, removed::add) } }
            }
        }
        waitForIdle()
        onNodeWithTag(ComposerTestTags.ATTACHMENTS).assertExists()
        onNode(hasText("1 / 5"), useUnmergedTree = true).assertExists()
        onNodeWithContentDescription("Next image", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithContentDescription("Previous image", useUnmergedTree = true).assertExists()
        // The first still-visible remove button belongs to a later image than index 0.
        onAllNodesWithContentDescription("Remove attachment", useUnmergedTree = true)[0].performClick()
        assertEquals(1, removed.size)
        assertTrue(removed.single() > 0, "removing a scrolled-to image reports its own index: $removed")
        System.getenv("CHAT_IMAGES_SNAPSHOT_DIR")?.let {
            File(it).mkdirs()
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(it, "composer-five-images.png"))
        }
    }

    private fun png(width: Int, height: Int, color: Color): MessageContentPart.Image {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        image.createGraphics().apply { this.color = color; fillRect(0, 0, width, height); dispose() }
        val bytes = ByteArrayOutputStream().use { out -> ImageIO.write(image, "png", out); out.toByteArray() }
        return MessageContentPart.Image(Base64.encode(bytes), "image/png")
    }
}
