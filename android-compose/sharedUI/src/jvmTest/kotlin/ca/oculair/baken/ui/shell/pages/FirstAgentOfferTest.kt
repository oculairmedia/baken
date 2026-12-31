@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.pages

import ca.oculair.baken.ui.shell.pages.conversations.FirstAgentOffer

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FirstAgentOfferTest {
    @Test fun onlyCompletedEmptyRosterQualifies() {
        val read = Result.success(Unit)
        val failure = IllegalStateException("offline")
        assertTrue(showFirstAgentOffer(read, true, false, null))
        assertFalse(showFirstAgentOffer(null, true, false, null))
        assertFalse(showFirstAgentOffer(read, true, true, null))
        assertFalse(showFirstAgentOffer(read, false, false, null))
        assertFalse(showFirstAgentOffer(Result.failure(failure), true, false, failure))
        assertFalse(showFirstAgentOffer(read, true, false, failure))
    }

    @Test fun oneTapOpensEditorOnce() = runDesktopComposeUiTest(width = 920, height = 680) {
        var opens = 0
        setContent { SharedMaterialTheme(darkTheme = true) { FirstAgentOffer({ opens++ }) } }
        val file = File("build/home-render").apply { mkdirs() }.resolve("first-agent-desktop-after.png")
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
        onNodeWithText("Create agent").performClick()
        runOnIdle { assertEquals(1, opens) }
    }
}
