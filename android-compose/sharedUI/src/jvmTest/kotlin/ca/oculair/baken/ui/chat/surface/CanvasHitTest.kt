@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.composer.COMPANION_TEST_AGENT
import ca.oculair.baken.ui.chat.surface.composer.CompanionTestPort
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.mascot.FakeMascotShell
import ca.oculair.baken.ui.mascot.MascotTransportLayer
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import ca.oculair.baken.ui.canvas.BoardInsertActions
import ca.oculair.baken.ui.canvas.CanvasCompactToolbar
import ca.oculair.baken.ui.canvas.CanvasControlsBridge
import ca.oculair.baken.ui.canvas.CompactToolbarActions
import io.ak1.drawbox.domain.model.Mode
import io.ak1.drawbox.domain.model.State
import io.ak1.drawbox.ui.controls.ControlsBarIntent

class CanvasHitTest {
    private var presentation by mutableStateOf(ChatSurfacePresentation.CanvasFirst)
    private val events = mutableListOf<PointerEventType>()
    private val tools = mutableListOf<ControlsBarIntent>()

    @Test
    fun touch() = runDesktopComposeUiTest(width = 412, height = 900) {
        mount(LettaHost.Touch)
        checkBoard()
        chatTap(TOUCH_HEAD_TAG)
        checkOpen(BUBBLE_CARD_TAG)
        roundTrip()
        checkOpen(BUBBLE_CARD_TAG)
        chatTap(BUBBLE_COLLAPSE_TAG)
        checkBoard()
    }

    @Test
    fun pointer() = runDesktopComposeUiTest(width = 1200, height = 900) {
        mount(LettaHost.Pointer)
        checkOpen(DOCK_SURFACE_TAG)
        chatTap(DOCK_BADGE_TAG)
        roundTrip()
        checkOpen(DOCK_SURFACE_TAG)
        chatTap(DOCK_COLLAPSE_TAG)
        checkBoard()
        chatTap("composer-live-stack")
        chatTap(DOCK_RESTORE_TAG)
    }

    private fun ComposeUiTest.roundTrip() {
        presentation = ChatSurfacePresentation.ChatFirst
        waitForIdle()
        presentation = ChatSurfacePresentation.CanvasFirst
        waitForIdle()
    }

    private fun ComposeUiTest.checkOpen(card: String) {
        checkBoard()
        chatTap(card)
        chatTap("composer-live-stack")
    }

    private fun ComposeUiTest.chatTap(tag: String) {
        events.clear()
        onNodeWithTag(tag, useUnmergedTree = true).performTouchInput { click() }
        waitForIdle()
        assertTrue(events.isEmpty(), "$tag leaked $events")
    }

    private fun ComposeUiTest.checkBoard() {
        events.clear()
        val start = Offset(70f, 32f)
        onRoot().performTouchInput { click(start) }
        waitForIdle()
        assertTrue(PointerEventType.Press in events && PointerEventType.Release in events)
        events.clear()
        onRoot().performTouchInput { swipe(start, Offset(240f, 32f), 250L) }
        waitForIdle()
        assertTrue(PointerEventType.Move in events)
        tools.clear()
        onNodeWithContentDescription("Draw").performTouchInput { click() }
        waitForIdle()
        assertEquals(ControlsBarIntent.SelectMode(Mode.PEN), tools.single())
    }

    private fun ComposeUiTest.mount(host: LettaHost) {
        val shell = FakeMascotShell(COMPANION_TEST_AGENT)
        val port = CompanionTestPort(typing = false)
        setContent {
            MaterialTheme {
                ProvideLettaHost(host) {
                    shell.Provide {
                        MascotTransportLayer(reducedMotion = false) {
                            LettaPageScaffold(insets = WindowInsets(0.dp, 0.dp, 0.dp, 0.dp)) {
                                ChatSurface(
                                    port = port,
                                    presentation = presentation,
                                    onIntent = {},
                                    host = ChatSurfaceHost(openCanvas = {}),
                                    canvas = { Board() },
                                )
                            }
                        }
                    }
                }
            }
        }
        waitForIdle()
    }

    @Composable
    private fun Board() {
        val recorder = Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) events.add(awaitPointerEvent().type)
            }
        }
        Box(recorder, contentAlignment = Alignment.BottomStart) {
            val board = State()
            CanvasCompactToolbar(
                state = CanvasControlsBridge.buildControlsBarState(board, false, false),
                properties = CanvasControlsBridge.buildProperties(board),
                actions = CompactToolbarActions(
                    dispatch = { tools.add(it) },
                    dispatchProperty = {},
                    insert = BoardInsertActions(null, {}, { _, _ -> }),
                    addAt = { Offset.Zero },
                ),
            )
        }
    }
}
