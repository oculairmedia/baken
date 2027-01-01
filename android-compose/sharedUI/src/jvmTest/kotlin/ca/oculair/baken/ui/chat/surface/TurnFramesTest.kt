package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.avatar.core.model.MascotShape
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.presence.AgentActivityKind
import ca.oculair.baken.data.presence.AgentPresence
import ca.oculair.baken.ui.chat.AgentActivity
import ca.oculair.baken.ui.chat.AgentActivityOrb
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.render.PendingToolCall
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.subagents.ActiveSubagent
import ca.oculair.baken.ui.chat.subagents.ActiveSubagentRings
import ca.oculair.baken.ui.components.beam.LettaBeamSpec
import ca.oculair.baken.ui.components.beam.lettaBorderBeam
import ca.oculair.baken.ui.mascot.FakeMascotShell
import ca.oculair.baken.ui.mascot.MascotLive
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanel
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellConversationRowModel
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.theme.LocalDecorationActive
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertTrue

/** Only the native Rive surface is a tagged box. The director and its frame clock are real. */
class TurnFramesTest {
    private enum class Turn { Rest, Thinking, Stream, Tool, Subagents, Other }

    @Test
    fun backgroundTurnsStopRequestingFrames() {
        println("turn active requested drawn (64 virtual ticks)")
        val restless = Turn.entries.filter { turn ->
            requests(turn, active = true)
            requests(turn, active = false) > if (turn == Turn.Stream) 40 else 6
        }
        assertTrue(restless.isEmpty(), "Continuous background frames: $restless")
    }

    private fun requests(turn: Turn, active: Boolean): Int {
        val count = Fixture(turn).measure(active)
        println("$turn $active ${count.requests} ${count.draws}")
        return count.requests
    }

    private class Fixture(private val turn: Turn) {
        private val current = turn != Turn.Rest && turn != Turn.Other
        private val shell = FakeMascotShell("a", layerMounted = false)
        private val message = UiMessage(id = "m", role = "assistant", content = "First", timestamp = "2026-09-30T18:02:00Z")
        private val state = ChatUiState(
            conversationState = ConversationState.Ready("c"), isLoadingMessages = false,
            messages = persistentListOf(message), isAgentTyping = current, isStreaming = turn == Turn.Stream,
            pendingTools = if (turn == Turn.Tool) persistentListOf(PendingToolCall("t", "Read", 1L)) else persistentListOf(),
        )
        private val port = ChatSurfaceUiTest.TestPort(state)
        var requests = 0
        var draws = 0

        fun measure(active: Boolean): Fixture {
            if (current) shell.registry.updatePresence(mapOf("a" to AgentPresence(AgentActivityKind.THINKING)))
            val scene = ImageComposeScene(width = 1024, height = 600) {
                CompositionLocalProvider(LocalDecorationActive provides active) {
                    MaterialTheme { shell.Provide { Content() } }
                }
            }
            try {
                repeat(120) { scene.render((it + 1) * 16_000_000L).close() }
                draws = 0
                repeat(64) { tick ->
                    if (turn == Turn.Stream) port.ui.value = state.copy(messages = persistentListOf(message.copy(content = "Text $tick")))
                    if (scene.hasInvalidations()) {
                        requests++
                        scene.render((121 + tick) * 16_000_000L).close()
                    }
                }
            } finally {
                scene.close()
            }
            return this
        }

        @Composable
        private fun Content() {
            Row(Modifier.drawWithContent { draws++; drawContent() }) {
                val row = ShellConversationRowModel("other", "Other", preview = "", timeLabel = "", thinking = turn == Turn.Other)
                val panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Agent", agentId = "a"), conversations = listOf(row))
                ShellAgentPanel(state = panel, actions = ShellAgentPanelActions(), modifier = Modifier.width(280.dp))
                if (turn != Turn.Rest) {
                    MascotLive("a", MascotIdentity(MascotShape.entries.first(), 0xFF00AA88.toInt()), 32.dp)
                    AgentActivityOrb(32.dp, AgentActivity.Working)
                    Box(Modifier.size(32.dp).lettaBorderBeam(LettaBeamSpec(listOf(Color.Red, Color.Blue), RectangleShape)))
                }
                if (turn == Turn.Subagents) {
                    ActiveSubagentRings(persistentListOf(ActiveSubagent("s", "Task", "agent", ActiveSubagent.Status.RUNNING)))
                }
                ChatSurface(port = port, presentation = ChatSurfacePresentation.ChatFirst, onIntent = {}, host = ChatSurfaceHost())
            }
        }
    }
}
