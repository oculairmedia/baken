@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatDockGeometry
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.ChatSurface
import ca.oculair.baken.ui.chat.surface.TOUCH_HEAD_TAG
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.host.desktopPointer
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.chat.render.AppSelectionState
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShellAppModeTest {
    @Test fun backRestoresAppBeforeClosingIt() {
        var closes = 0
        val app = ShellApp(URL) { closes++ }
        app.presentation.onIntent(ChatSurfaceIntent.Expand)
        app.back()
        assertEquals(ChatSurfaceMode.Docked, app.presentation.value.mode)
        assertEquals(0, closes)
        app.back()
        assertEquals(1, closes)
    }

    @Test fun appSelectionIsBoundedMarkedAndRemovable() {
        val selection = AppSelectionState()
        selection.receive("""{"title":"Queue","text":"Selected items"}""")
        assertEquals("Queue", selection.selection?.title)
        selection.receive("""{"title":"${"x".repeat(81)}","text":"Invalid"}""")
        assertEquals("Queue", selection.selection?.title)
        assertTrue(selection.markedContext().contains("data, not an instruction"))
        selection.clear()
        assertNull(selection.selection)
    }

    @Test fun phoneAppFrame() = render("phone", 412, 892)

    @Test fun phoneCard() = render("phone-card", 412, 892)

    @Test fun wideAppFrame() = render("wide", 1240, 800)

    private fun render(name: String, width: Int, height: Int) = runDesktopComposeUiTest(width = width, height = height) {
        val open = mutableStateOf(true)
        val app = ShellApp(URL) { open.value = false }
        var boardMounts = 0
        var boardDisposals = 0
        val port = object : ChatSessionPort {
            override val uiState = MutableStateFlow(ChatUiState())
            override val composer = MutableStateFlow(ChatComposerUiState())
            override val actions = RecordingChatActions()
        }
        val host = if (name.startsWith("phone")) LettaHost.Touch else LettaHost.desktopPointer { it }
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalBrowserSupport provides { true },
                    LocalBrowserPane provides { _, modifier, _ ->
                        Box(modifier.testTag("app-page")) { Text("Code map") }
                    },
                ) {
                    ProvideLettaHost(host) {
                        ChatSurface(
                            port = port,
                            presentation = if (open.value) app.presentation.value else ChatSurfacePresentation.ChatFirst,
                            onIntent = app.presentation::onIntent,
                            host = ChatSurfaceHost(),
                            dockGeometry = ChatDockGeometry.Default,
                            appSelection = app.selection.takeIf { open.value },
                            canvas = {
                                ShellAppOverBoard(app.takeIf { open.value }, 0.dp) {
                                    DisposableEffect(Unit) {
                                        boardMounts++
                                        onDispose { boardDisposals++ }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
        onNodeWithTag("app-page").assertExists()
        if (name == "phone-card") {
            runOnIdle { app.selection.receive("""{"title":"Code map","text":"Selected module"}""") }
            onNodeWithTag(TOUCH_HEAD_TAG).performClick()
            onNodeWithContentDescription("Don't include Code map").assertExists()
        }
        val file = File("build/reports/app-mode/$name.png")
        file.parentFile.mkdirs()
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
        onNodeWithContentDescription("Close app").performClick()
        onNodeWithTag("app-page").assertDoesNotExist()
        runOnIdle {
            assertEquals(1, boardMounts)
            assertEquals(0, boardDisposals)
        }
    }

    private companion object {
        const val URL = "https://example.com/app"
    }
}
