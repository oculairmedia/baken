package ca.oculair.baken.ui.shell.workspace

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.onNodeWithContentDescription
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.canvas.CanvasSessionRegistry
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.ui.canvas.LocalCanvasSessionRegistry
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatDockGeometry
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The conversation board the shared page mounts registers in the host's [CanvasSessionRegistry]
 * (provided as [LocalCanvasSessionRegistry]), so the host's canvas_* tools edit the board on screen
 * (letta-mobile-n2stx.2.1, B0), and leaves it when the page goes.
 */
@OptIn(ExperimentalTestApi::class)
class ShellChatBoardRegistryUiTest {
    private class Port : ChatSessionPort {
        override val uiState = MutableStateFlow(
            ChatUiState(
                conversationState = ConversationState.Ready(CONVERSATION),
                isLoadingMessages = false,
                agentName = "Meridian",
                agentId = AGENT,
            ),
        )
        override val composer = MutableStateFlow(ChatComposerUiState())
        override val actions: ChatActions = RecordingChatActions()
    }

    @Test
    fun theMountedBoardIsTheSessionTheRegistryHandsOutUntilThePageLeaves() = runComposeUiTest {
        val registry = CanvasSessionRegistry()
        val shown = mutableStateOf(true)
        val slot = mutableStateOf<ModuleSlot?>(null)
        val layout = ShellLayoutConfigStore(InMemorySecureSettingsStore(), "app-board-test")
        val canvasId = CanvasId.forConversation(ConversationId(CONVERSATION))
        val page = ShellChatPage(
            port = Port(),
            host = ChatSurfaceHost(openCanvas = {}),
            board = ShellChatBoard(store = InMemoryCanvasDocumentStore()),
            owner = ShellCanvasOwner(conversationId = CONVERSATION, agentId = AGENT, agentName = "Meridian"),
            dockGeometry = mutableStateOf<ChatDockGeometry?>(null),
        )
        var shownBoard: CanvasId? = null
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalCanvasSessionRegistry provides registry,
                    LocalBrowserLayout provides layout,
                    LocalBrowserSupport provides { false },
                    LocalShellAppSlot provides slot.value,
                ) {
                    if (shown.value) {
                        ShellChatDestination(
                            page = page,
                            presentation = ShellChatPresentation(ChatSurfacePresentation.initial(openOnCanvas = true, hasCanvas = true)),
                            look = ShellChatLook(onBoardShown = { shownBoard = it }),
                        )
                    }
                }
            }
        }

        waitUntil(timeoutMillis = TIMEOUT_MILLIS) { registry.get(canvasId) != null && shownBoard == canvasId }
        assertEquals(canvasId, registry.get(canvasId)?.canvasId)

        val mounted = registry.get(canvasId)
        runOnIdle { slot.value = ModuleSlot(ShellViews.APP, "https://example.com") }
        onNodeWithContentDescription("Close app").assertExists()
        runOnIdle {
            kotlin.test.assertSame(mounted, registry.get(canvasId))
            slot.value = null
        }
        waitUntil(timeoutMillis = TIMEOUT_MILLIS) { shownBoard == canvasId }
        kotlin.test.assertSame(mounted, registry.get(canvasId))

        runOnIdle { shown.value = false }
        waitUntil(timeoutMillis = TIMEOUT_MILLIS) { registry.get(canvasId) == null }
        assertNull(registry.get(canvasId))
    }

    private companion object {
        const val CONVERSATION = "conv-1"
        const val AGENT = "agent-1"
        const val TIMEOUT_MILLIS = 10_000L
    }
}
