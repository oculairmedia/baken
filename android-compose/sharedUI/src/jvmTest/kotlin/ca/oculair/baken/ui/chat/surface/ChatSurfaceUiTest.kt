@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import ca.oculair.baken.data.a2ui.A2uiSurfaceState
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.placement.ChatExecution
import ca.oculair.baken.ui.chat.placement.ChatMoves
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.composer.ComposerTestTags
import ca.oculair.baken.ui.chat.surface.timeline.ChatTimelineTags
import ca.oculair.baken.ui.theme.ChatTimelineDimens
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost

/** The whole shared page's own layers (letta-mobile-bglj6.1). */
class ChatSurfaceUiTest {
    internal class TestPort(state: ChatUiState, composer: ChatComposerUiState = ChatComposerUiState(canSend = true)) :
        ChatSessionPort {
        val ui = MutableStateFlow(state)
        override val uiState: StateFlow<ChatUiState> = ui
        override val composer: StateFlow<ChatComposerUiState> = MutableStateFlow(composer)
        val recording = RecordingChatActions()
        override val actions: ChatActions = recording
    }

    private val ready = ChatUiState(
        conversationState = ConversationState.Ready("conv-1"),
        isLoadingMessages = false,
        messages = persistentListOf(
            UiMessage(id = "u1", role = "user", content = "Hello there", timestamp = "2026-09-30T18:02:00Z"),
        ),
    )

    private fun ComposeUiTest.show(
        port: TestPort,
        presentation: ChatSurfacePresentation,
        platform: ChatSurfacePlatform = ChatSurfacePlatform.Default,
        withCanvas: Boolean = true,
    ) {
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 480.dp, height = 720.dp)) {
                    ChatSurface(
                        port = port,
                        presentation = presentation,
                        onIntent = {},
                        host = ChatSurfaceHost(),
                        platform = platform,
                        canvas = if (withCanvas) ({ _ -> Text("CANVAS") }) else null,
                    )
                }
            }
        }
    }

    @Test
    fun remoteHolderUsesTheNormalComposerSend() = runComposeUiTest {
        val port = TestPort(
            ready.copy(agentId = "agent-1"),
            ChatComposerUiState(text = "Send to Desktop", canSend = true),
        )
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalChatExecution provides ChatExecution("Desktop", null, null, null, ChatMoves()),
                ) {
                    ChatSurface(
                        port = port,
                        presentation = ChatSurfacePresentation.ChatFirst,
                        onIntent = {},
                        host = ChatSurfaceHost(),
                    )
                }
            }
        }
        onNodeWithTag(ComposerTestTags.SEND).performClick()
        runOnIdle { assertEquals(1, port.recording.calls.count { it == "send" }) }
        onNodeWithText("Choose the paired holder before sending.").assertDoesNotExist()
        onNodeWithText("Verify").assertDoesNotExist()
    }

    @Test
    fun timelineOverlayDrawsOverTheFullScreenTimeline() = runComposeUiTest {
        show(
            TestPort(ready),
            ChatSurfacePresentation.ChatFirst,
            platform = ChatSurfacePlatform(timelineOverlay = { Text("RINGS") }),
        )
        onNodeWithText("RINGS").assertExists()
        onNodeWithText("Hello there").assertExists()
    }

    @Test
    fun temporarilyDisabledOrdinaryComposerKeepsTheNewConversationWelcome() = runComposeUiTest {
        val empty = ChatUiState(
            conversationState = ConversationState.NoConversation,
            isLoadingMessages = false,
            messages = persistentListOf(),
        )
        val port = TestPort(empty, ChatComposerUiState(canSend = false, acceptsInput = false))

        show(port, ChatSurfacePresentation.ChatFirst)

        onNodeWithTag(ChatTimelineTags.WELCOME).assertExists()
        onNodeWithTag(ChatTimelineTags.EMPTY).assertDoesNotExist()
        onNodeWithText("How do I get started?").assertExists()
    }

    @Test
    fun anErrorIsShownOnceThenClearedInFullScreen() = runComposeUiTest {
        val port = TestPort(ready.copy(error = "Send failed"))
        show(port, ChatSurfacePresentation.ChatFirst)
        outlastTheSnackbar()
        waitUntil(timeoutMillis = 10_000) { port.recording.clearedErrors == 1 }
    }

    @Test
    fun anErrorReachesTheUserWhileDocked() = runComposeUiTest {
        val port = TestPort(ready)
        show(port, ChatSurfacePresentation.CanvasFirst)
        runOnIdle { port.ui.value = ready.copy(error = "Send failed") }
        onNodeWithText("Send failed").assertExists()
        outlastTheSnackbar()
        waitUntil(timeoutMillis = 10_000) { port.recording.clearedErrors == 1 }
    }

    /**
     * A short snackbar stays about 4 s. Advance the test clock past it rather than waiting in real
     * time; the waits that follow then return at once.
     */
    private fun ComposeUiTest.outlastTheSnackbar() {
        mainClock.advanceTimeBy(SNACKBAR_SHORT_OUTLAST_MS)
    }

    private companion object {
        const val SNACKBAR_SHORT_OUTLAST_MS = 6_000L
        val MIN_TOUCH_TARGET = 48.dp
    }

    @Test
    fun a2uiSurfacesShowAboveTheDock() = runComposeUiTest {
        val surface = A2uiSurfaceState(surfaceId = "surface-1", rootComponentId = null, components = emptyMap())
        show(TestPort(ready.copy(a2uiSurfaces = persistentMapOf("surface-1" to surface))), ChatSurfacePresentation.CanvasFirst)
        onNodeWithTag(ChatTimelineTags.A2UI_STACK).assertExists()
    }

    private val history = (0 until 120).map { i ->
        UiMessage(
            id = "m$i",
            role = if (i % 2 == 0) "user" else "assistant",
            content = "message $i",
            timestamp = "2026-09-30T%02d:%02d:00Z".format(i / 60, i % 60),
        )
    }

    /** The full-screen page scrolled up into [history], in [style]. */
    private fun ComposeUiTest.showScrolledUp(style: LettaInput) {
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 480.dp, height = 720.dp)) {
                    ProvideLettaHost(LettaHost(input = style)) {
                        ChatSurface(
                            port = TestPort(ready.copy(messages = history.toPersistentList())),
                            presentation = ChatSurfacePresentation.ChatFirst,
                            onIntent = {},
                            host = ChatSurfaceHost(),
                            platform = ChatSurfacePlatform(showKeyboardHints = false),
                        )
                    }
                }
            }
        }
        onNodeWithTag(ChatTimelineTags.LIST).performScrollToIndex(60)
        waitForIdle()
    }

    /** Touch: Android's FAB at the bottom end, just above the composer bar (feature-chat ChatMessageList). */
    @Test
    fun onTouchScrollToLatestSitsAtTheBottomEndAboveTheComposer() = runComposeUiTest {
        showScrolledUp(LettaInput.Touch)
        val button = onNodeWithTag(ChatTimelineTags.SCROLL_TO_LATEST).getBoundsInRoot()
        val list = onNodeWithTag(ChatTimelineTags.LIST).getBoundsInRoot()
        val composer = onNodeWithTag(ComposerTestTags.TOUCH_BAR).getBoundsInRoot()
        // The 40dp FAB is centred in Material's 48dp touch target, as on Android.
        val inset = ChatTimelineDimens.scrollToLatestTouchInset + (MIN_TOUCH_TARGET - button.width) / 2
        assertEquals((list.right - inset).value, button.right.value, absoluteTolerance = 1f)
        assertEquals((list.bottom - inset).value, button.bottom.value, absoluteTolerance = 1f)
        assertTrue(button.bottom <= composer.top, "the button sits above the composer: $button over $composer")
    }

    /** Pointer keeps desktop's quiet squircle, centred over the reading area. */
    @Test
    fun onPointerScrollToLatestStaysCentredOverTheList() = runComposeUiTest {
        showScrolledUp(LettaInput.Pointer)
        val button = onNodeWithTag(ChatTimelineTags.SCROLL_TO_LATEST).getBoundsInRoot()
        val list = onNodeWithTag(ChatTimelineTags.LIST).getBoundsInRoot()
        val card = onNodeWithTag(ComposerTestTags.CARD).getBoundsInRoot()
        assertEquals(((list.left + list.right) / 2).value, ((button.left + button.right) / 2).value, absoluteTolerance = 1f)
        // Nothing stands above the prompt, so the button rests one gap above the prompt itself.
        assertEquals((card.top - LettaDimens.Space.lg).value, button.bottom.value, absoluteTolerance = 1f)
    }

    @Test
    fun scrollPositionSurvivesDockingAndExpanding() = runComposeUiTest {
        val port = TestPort(ready.copy(messages = history.toPersistentList()))
        var presentation by mutableStateOf(ChatSurfacePresentation.ChatFirst)
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 480.dp, height = 720.dp)) {
                    ChatSurface(port = port, presentation = presentation, onIntent = {}, host = ChatSurfaceHost(), canvas = { _ -> Text("CANVAS") })
                }
            }
        }
        onNodeWithTag(ChatTimelineTags.LIST).performScrollToIndex(60)
        onNodeWithTag(ChatTimelineTags.SCROLL_TO_LATEST).assertExists()

        runOnIdle { presentation = ChatSurfacePresentation.CanvasFirst }
        runOnIdle { presentation = ChatSurfacePresentation.ChatFirst }

        // Still reading where the user left off, not snapped back to the newest message.
        onNodeWithTag(ChatTimelineTags.SCROLL_TO_LATEST).assertExists()
    }

    @Test
    fun theFullScreenComposerReportsItsHeight() = runComposeUiTest {
        val heights = mutableListOf<androidx.compose.ui.unit.Dp>()
        show(
            TestPort(ready),
            ChatSurfacePresentation.ChatFirst,
            platform = ChatSurfacePlatform(onComposerHeightChange = { heights += it }),
        )
        waitUntil(timeoutMillis = 10_000) { heights.isNotEmpty() }
        val reported = heights.last()
        kotlin.test.assertTrue(reported > 0.dp && reported < 720.dp, "composer height was $reported")
    }

    @Test
    fun theDockDoesNotReportAComposerHeight() = runComposeUiTest {
        val heights = mutableListOf<androidx.compose.ui.unit.Dp>()
        show(
            TestPort(ready),
            ChatSurfacePresentation.CanvasFirst,
            platform = ChatSurfacePlatform(onComposerHeightChange = { heights += it }),
        )
        waitForIdle()
        kotlin.test.assertTrue(heights.isEmpty(), "the dock reported $heights")
    }

    @Test
    fun timelineOverlayIsNotDrawnWhileDocked() = runComposeUiTest {
        show(
            TestPort(ready),
            ChatSurfacePresentation.CanvasFirst,
            platform = ChatSurfacePlatform(timelineOverlay = { Text("RINGS") }),
        )
        onNodeWithText("RINGS").assertDoesNotExist()
    }
}
