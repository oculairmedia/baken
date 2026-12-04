@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.shell.ShellChatPort
import com.letta.mobile.data.shell.ShellConversationRef
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellWorkspaceNavigator
import com.letta.mobile.data.shell.ShellWorkspaceState
import com.letta.mobile.ui.canvas.LocalCanvasSessionRegistry
import com.letta.mobile.ui.canvas.boards.ProvideCanvasBoardSource
import com.letta.mobile.ui.shell.acceptance.AcceptanceWorkspace
import kotlin.test.Test
import kotlin.test.assertEquals

/** A mouse's side buttons, pressed anywhere in the shared workspace, step through its history. */
class ShellMouseNavigationTest {
    private val a = AgentId("a")
    private val b = AgentId("b")
    private val a1 = ConversationId("a1")
    private val b2 = ConversationId("b2")

    @Test
    fun backAndForwardButtonsStepThroughTheWorkspaceHistory() = runDesktopComposeUiTest(width = WIDTH, height = HEIGHT) {
        val fixture = AcceptanceWorkspace()
        val state = ShellWorkspaceState().apply { bindSource("source", 1) }
        val chat = RecordingChat(listOf(ShellConversationRef(a1, a, "2026-12-04"), ShellConversationRef(b2, b, "2026-12-04")))
        val navigator = ShellWorkspaceNavigator(state, chat)
        navigator.openConversation(a1)
        navigator.openConversation(b2)
        setContent {
            CompositionLocalProvider(LocalCanvasSessionRegistry provides fixture.registry) {
                ProvideCanvasBoardSource(fixture.boards) {
                    LettaShellWorkspace(
                        fixture.state(fixture.lanes()),
                        fixture.host(navigator.workspaceNavigationActions()),
                        Modifier.size(WIDTH.dp, HEIGHT.dp),
                    )
                }
            }
        }
        val page = onNodeWithTag(AcceptanceWorkspace.PAGE)

        page.click(BACK)
        runOnIdle {
            assertEquals(a1, state.currentFocus.conversationId)
            assertEquals(a1, chat.selected.last())
        }

        page.click(FORWARD)
        runOnIdle {
            assertEquals(b2, state.currentFocus.conversationId)
            assertEquals(b2, chat.selected.last())
        }

        page.click(BACK)
        page.click(BACK)
        runOnIdle { assertEquals(ShellDestination.Home, state.page) }

        // Nothing behind Home: the press is answered and nothing moves.
        page.click(BACK)
        runOnIdle { assertEquals(ShellDestination.Home, state.page) }
    }

    private fun SemanticsNodeInteraction.click(button: MouseButton) = performMouseInput {
        moveTo(center)
        press(button)
        release(button)
    }

    private class RecordingChat(private val all: List<ShellConversationRef>) : ShellChatPort {
        val selected = mutableListOf<ConversationId>()
        override val selectedConversation: ConversationId? get() = selected.lastOrNull()
        override fun conversations(): List<ShellConversationRef> = all
        override fun selectConversation(conversation: ConversationId) {
            selected += conversation
        }
        override fun createConversationForAgent(agent: AgentId, onCreated: (ConversationId) -> Unit) = Unit
        override fun startNewChat(agent: AgentId?) = Unit
        override fun send(conversation: ConversationId, text: String) = Unit
        override fun stageComposerText(text: String) = Unit
    }

    private companion object {
        const val WIDTH = 1200
        const val HEIGHT = 800

        /** The ids Compose gives a mouse's side buttons (PointerButton.Back and PointerButton.Forward). */
        val BACK = MouseButton(3)
        val FORWARD = MouseButton(4)
    }
}
