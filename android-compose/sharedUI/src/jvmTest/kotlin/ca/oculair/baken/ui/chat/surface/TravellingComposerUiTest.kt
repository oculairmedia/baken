@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import kotlin.math.abs
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.chat.layout.ChatViews
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.composer.COMPANION_TEST_AGENT
import ca.oculair.baken.ui.chat.surface.composer.CompanionSeatAnchors
import ca.oculair.baken.ui.chat.surface.composer.CompanionTestPort
import ca.oculair.baken.ui.chat.surface.composer.LocalCompanionSeatAnchors
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.mascot.FakeMascotShell
import ca.oculair.baken.ui.mascot.MascotStage
import ca.oculair.baken.ui.mascot.MascotTransport
import ca.oculair.baken.ui.mascot.MascotTransportLayer
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TravellingComposerUiTest {
    private val shell = FakeMascotShell(COMPANION_TEST_AGENT)
    private val port = CompanionTestPort(typing = false)
    private var presentation by mutableStateOf(ChatSurfacePresentation.CanvasFirst)
    private var navigation by mutableStateOf(0.dp)
    private lateinit var anchors: CompanionSeatAnchors

    private fun ComposeUiTest.mount(host: LettaHost, first: Boolean = false) {
        val order = if (first) listOf(ChatViews.COMPOSER, ChatViews.TRANSCRIPT) else ChatViews.Default
        setContent {
            MaterialTheme {
                ProvideLettaHost(host) {
                    shell.Provide {
                        CompositionLocalProvider(LocalChatLane provides order.map { it to null }) {
                            MascotTransportLayer(reducedMotion = false) {
                                LettaPageScaffold(insets = WindowInsets(0.dp, 0.dp, 0.dp, navigation)) {
                                    ChatSurface(
                                        port = port,
                                        presentation = presentation,
                                        onIntent = {},
                                        host = ChatSurfaceHost(openCanvas = {}),
                                        canvas = {
                                            anchors = checkNotNull(LocalCompanionSeatAnchors.current)
                                            Box(Modifier.fillMaxSize())
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun badgeAndPromptReportSeparateAnchorsThroughoutTravel() = runDesktopComposeUiTest(width = 1200, height = 800) {
        mount(LettaHost.Pointer)
        mainClock.autoAdvance = false
        val key = MascotTransport.SeatKey(COMPANION_TEST_AGENT, MascotStage.COMPOSER_COMPANION)
        fun center() = assertNotNull(shell.transport.seat(key)).bounds.center
        for (destination in listOf(ChatSurfacePresentation.ChatFirst, ChatSurfacePresentation.CanvasFirst)) {
            val start = center()
            presentation = destination
            val samples = List(30) { index ->
                mainClock.advanceTimeBy(16)
                waitForIdle()
                if (index in 4..16) {
                    val dock = assertNotNull(anchors.docked)
                    val page = assertNotNull(anchors.page)
                    assertTrue(dock.owner !== page.owner)
                }
                center()
            }
            val distance = (samples.last() - start).getDistance()
            assertTrue(distance > 0f)
            (listOf(start) + samples).zipWithNext { a, b ->
                assertTrue((b - a).getDistance() < distance / 3f, "seat jumped $a -> $b")
            }
        }
    }

    /** With the agent idle the spot above the bar is folded away; it must still say where it is, not the window's corner. */
    @Test
    fun theIdleMascotTravelsBetweenItsHeadAndTheBar() = runDesktopComposeUiTest(width = 412, height = 844) {
        mount(LettaHost.Touch)
        mainClock.autoAdvance = false
        for (destination in listOf(ChatSurfacePresentation.ChatFirst, ChatSurfacePresentation.CanvasFirst)) {
            presentation = destination
            var reported = 0
            repeat(40) { frame ->
                mainClock.advanceTimeBy(16)
                waitForIdle()
                val page = anchors.page?.rect ?: return@repeat
                reported++
                assertTrue(page.center.y > 844f / 2, "frame $frame to $destination: the spot above the bar is at $page")
            }
            assertTrue(reported > 0, "the bar never reported a spot on the way to $destination")
        }
    }

    /** Idle, the mascot shows only on the canvas: it comes and goes at its own place there and never crosses the screen. */
    @Test
    fun theIdleMascotStaysAtItsPlaceOnTheCanvas() = runDesktopComposeUiTest(width = 412, height = 844) {
        mount(LettaHost.Touch)
        val key = MascotTransport.SeatKey(COMPANION_TEST_AGENT, MascotStage.COMPOSER_COMPANION)
        val home = assertNotNull(shell.transport.seat(key)).bounds
        mainClock.autoAdvance = false
        val back = listOf(ChatSurfacePresentation.ChatFirst, ChatSurfacePresentation.CanvasFirst)
        for (destination in back + back) {
            presentation = destination
            val widths = List(40) { frame ->
                mainClock.advanceTimeBy(16)
                waitForIdle()
                val seat = shell.transport.seat(key)?.bounds?.takeIf { it.width > 1f } ?: return@List 0f
                val sideways = abs(seat.center.x - home.center.x)
                assertTrue(sideways <= 3f && seat.top >= home.top - home.height / 4, "frame $frame to $destination: $seat, home $home")
                seat.width
            }
            assertTrue(widths.count { it > 1f && it < home.width - 1f } >= 3, "it must grow or shrink, not pop: $widths")
        }
        assertEquals(home, assertNotNull(shell.transport.seat(key)).bounds)
    }

    @Test fun pointerComposerFirst() = order(LettaHost.Pointer, true)
    @Test fun phoneComposerFirst() = order(LettaHost.Touch, true)
    @Test fun pointerComposerLast() = order(LettaHost.Pointer, false)
    @Test fun phoneComposerLast() = order(LettaHost.Touch, false)

    private fun order(host: LettaHost, first: Boolean) = runDesktopComposeUiTest(width = 412, height = 844) {
        mount(host, first)
        if (host == LettaHost.Touch) onNodeWithTag(TOUCH_HEAD_TAG).performClick()
        fun bounds(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val dock = bounds("composer-live-stack")
        presentation = ChatSurfacePresentation.ChatFirst
        waitForIdle()
        val page = bounds("composer-live-stack")
        assertEquals(bounds("composer-page-anchor"), page)
        if (first) assertEquals(0f, page.top) else assertEquals(844f, page.bottom)
        navigation = 48.dp
        waitForIdle()
        assertEquals(page, bounds("composer-live-stack"), "navigation clearance belongs to the host")
        presentation = ChatSurfacePresentation.CanvasFirst
        waitForIdle()
        assertEquals(dock, bounds("composer-live-stack"))
    }
}
