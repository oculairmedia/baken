@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.timeline.rows.ChatRowTestTags
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.shell.workspace.LocalBrowserLayout
import ca.oculair.baken.ui.shell.workspace.LocalPlacementTabs
import ca.oculair.baken.ui.shell.workspace.ShellPlacementTabs
import ca.oculair.baken.ui.shell.workspace.ProvideShellBrowserLinks
import ca.oculair.baken.ui.text.routePressesLikeTheDesktopWindow
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test

/**
 * letta-mobile-m8qa2: the desktop app quit when a mouse press or drag landed on a reply's text.
 *
 * A settled reply's text sits in a SelectionContainer, and a right-click on one of its links opens
 * "Open in new tab" in a menu drawn inside the reply. The menu is a layout root of its own, and its
 * label registered with the reply's container. The next press on the reply sorted the container's
 * texts by position across the two roots, Compose threw "layouts are not part of the same
 * hierarchy", and nothing caught it before the main thread. This drives that through the real chat
 * page: open the menu, then drag across the reply.
 */
class ChatReplySelectionCrashTest {
    private val state = ChatUiState(
        conversationState = ConversationState.Ready("conv-1"),
        isLoadingMessages = false,
        messages = persistentListOf(
            UiMessage(id = "u1", role = "user", content = "Where are the docs?", timestamp = "2026-12-20T21:57:00Z"),
            UiMessage(id = "a1", role = "assistant", content = REPLY, timestamp = "2026-12-20T21:57:05Z", runId = "run-1"),
        ),
    )

    @Test
    fun aMouseDragOnAReplyWithItsLinkMenuOpenSelectsInsteadOfCrashing() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        showChat()
        val link = onAllNodesWithText(LINK_TEXT, substring = true).onFirst()
        link.performMouseInput {
            moveTo(Offset(LINK_X, centerY))
            press(MouseButton.Secondary)
            release(MouseButton.Secondary)
        }
        onNodeWithText(MENU_LABEL).assertExists()
        routePressesLikeTheDesktopWindow()
        dragAcrossTheReply()
        onNodeWithTag(ChatRowTestTags.AGENT_TEXT_BODY, useUnmergedTree = true).assertExists()
    }

    @Test
    fun aMouseDragOnAReplyWithNoMenuOpenStillSelects() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        showChat()
        dragAcrossTheReply()
        onNodeWithTag(ChatRowTestTags.AGENT_TEXT_BODY, useUnmergedTree = true).assertExists()
    }

    private fun DesktopComposeUiTest.showChat() {
        val store = ShellLayoutConfigStore(InMemorySecureSettingsStore(), "reply-selection-crash")
        setContent {
            MaterialTheme {
                ProvideLettaHost(LettaHost.Pointer) {
                    CompositionLocalProvider(LocalBrowserLayout provides store, LocalPlacementTabs provides ShellPlacementTabs()) {
                        ProvideShellBrowserLinks {
                            Box(Modifier.size(WIDTH.dp, HEIGHT.dp)) {
                                ChatSurface(
                                    port = ChatSurfaceUiTest.TestPort(state),
                                    presentation = ChatSurfacePresentation.ChatFirst,
                                    onIntent = {},
                                    host = ChatSurfaceHost(openCanvas = {}, showOnCanvas = {}),
                                )
                            }
                        }
                    }
                }
            }
        }
        waitUntil(timeoutMillis = PARSE_TIMEOUT_MILLIS) {
            onAllNodesWithText(LINK_TEXT, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun DesktopComposeUiTest.dragAcrossTheReply() {
        onNode(hasText(LINK_TEXT, substring = true)).performMouseInput {
            moveTo(Offset(DRAG_START_X, centerY))
            press()
            moveBy(Offset(DRAG_PX, 0f))
            release()
        }
        waitForIdle()
    }

    private companion object {
        const val WIDTH = 900
        const val HEIGHT = 700
        const val LINK_TEXT = "documentation"
        const val REPLY = "[$LINK_TEXT](https://example.com/docs) has every step, and these plain words follow it to drag across."
        const val MENU_LABEL = "Open in new tab"
        const val LINK_X = 8f
        const val DRAG_START_X = 200f
        const val DRAG_PX = 120f
        const val PARSE_TIMEOUT_MILLIS = 20_000L
    }
}
