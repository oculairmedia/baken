package ca.oculair.baken.ui.navigation

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellRoute
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.backOrHome
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.feature.chat.route.AgentChatRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.jupiter.api.Tag
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties

/**
 * Pins what a chat opened by the shell's verbs carries: the agent, the conversation, the freshness
 * nonce and the first message, and no project. The route is the page's only input, so a route built
 * without project metadata cannot open a project chat.
 */
@Tag("unit")
class ChatRouteOpenedByShellTest {
    private val agent = AgentId("agent-1")
    private val conversation = ConversationId("c-1")
    private val fleet = listOf(Conversation(id = conversation, agentId = agent))
    private val workspace = ShellWorkspaceState(ShellDestination.Home)
    private val port = AndroidShellChatPort(workspace, { fleet }, { listOf(agent) }, clock = { 7L })

    @Test
    fun `the provider tab survives Android rebuilding its navigator twice`() {
        for (route in listOf("providers?section=keys", "providers?section=voice")) {
            ShellWorkspaceNavigator(workspace, port).navigate(requireNotNull(ShellRoute.decode(route)))
            repeat(2) {
                val rebound = ShellWorkspaceNavigator(workspace, port)
                assertEquals(route, ShellRoute.encode(rebound.state.destination))
            }
        }
    }

    @Test
    fun `back from provider login restores the exact chat in the Android port`() {
        val first = ShellWorkspaceNavigator(workspace, port)
        first.openConversation(conversation)
        first.navigate(ShellDestination.Providers.ApiKeys)
        ShellWorkspaceNavigator(workspace, port).backOrHome()
        assertEquals(ShellDestination.Chat(agent.value, conversation.value), workspace.destination)
        assertEquals(conversation.value, openedRoute().conversationId)
    }

    @Test
    fun `system back from a second agent returns to the first agent's chat, then Home`() {
        val other = AgentId("agent-2")
        val otherChat = ConversationId("c-2")
        val both = fleet + Conversation(id = otherChat, agentId = other)
        val port = AndroidShellChatPort(workspace, { both }, { listOf(agent, other) }, clock = { 7L })
        val navigator = ShellWorkspaceNavigator(workspace, port)
        navigator.openConversation(conversation)
        navigator.openAgent(other)
        assertEquals(ShellDestination.Chat(other.value, otherChat.value), workspace.destination)

        navigator.backOrHome()
        assertEquals(ShellDestination.Chat(agent.value, conversation.value), workspace.destination)
        assertEquals(conversation, port.opening?.conversation)
        assertEquals(agent, port.opening?.agent)

        navigator.backOrHome()
        assertEquals(ShellDestination.Home, workspace.destination)
    }

    @Test
    fun `system back with nothing behind goes Home`() {
        val start = ShellWorkspaceState(ShellDestination.Chat(agent.value, conversation.value))
        ShellWorkspaceNavigator(start, AndroidShellChatPort(start, { fleet }, { listOf(agent) }, clock = { 7L })).backOrHome()
        assertEquals(ShellDestination.Home, start.destination)
    }

    @Test
    fun `a selected conversation opens a route with no project`() {
        port.selectConversation(conversation)

        assertNoProject(openedRoute())
        assertEquals(agent.value, openedRoute().agentId)
        assertEquals(conversation.value, openedRoute().conversationId)
        assertNull(openedRoute().freshRouteKey)
    }

    @Test
    fun `a new chat is fresh and carries no project either`() {
        port.startNewChat(agent)

        val route = openedRoute()
        assertNoProject(route)
        assertNull("a new chat opens no conversation", route.conversationId)
        assertEquals(7L, route.freshRouteKey)
    }

    @Test
    fun `a prompt sent into a conversation travels as the route's first message`() {
        port.send(conversation, "hello")

        val route = openedRoute()
        assertNoProject(route)
        assertEquals("hello", route.initialMessage)
        assertEquals(conversation.value, route.conversationId)
    }

    /**
     * The production projection over the opening the shell's verb produced: the very `toRoute()` the
     * chat page opens, so a project that reaches the page must reach this list first.
     */
    private fun openedRoute(): AgentChatRoute {
        val opening = requireNotNull(port.opening) { "the verb opened nothing" }
        return opening.toRoute()
    }

    private fun assertNoProject(route: AgentChatRoute) {
        val carried = projectFields.mapNotNull { field -> field.get(route)?.let { field.name to it } }
        assertTrue("the shell's route carries project metadata: $carried", carried.isEmpty())
    }

    private companion object {
        private val projectFields = AgentChatRoute::class.memberProperties.filter {
            it.visibility == KVisibility.PUBLIC && it.name.startsWith("project")
        }
    }
}
