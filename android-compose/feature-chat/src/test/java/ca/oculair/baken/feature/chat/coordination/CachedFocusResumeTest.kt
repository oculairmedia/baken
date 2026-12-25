package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class CachedFocusResumeTest {
    @Test
    fun cachedResumeDoesNotWaitForRefresh() = runTest {
        val agent = AgentId("agent-a")
        val old = ConversationId("cached")
        val refresh = CompletableDeferred<Boolean>()
        val repository = mockk<IConversationRepository> {
            every { getCachedConversations(agent) } returns listOf(Conversation(old, agent))
            coEvery { refreshConversationsIfStale(agent, any()) } coAnswers { refresh.await() }
        }
        val owner = ShellWorkspaceState(ShellDestination.Chat(agent.value)).apply { bindSource("source", 1L) }
        val resolver = ChatSessionResolver(mockk(), repository, backgroundScope)
        val resolved = async { resolver.resolveFocus(owner, owner.requestToken(), 30.seconds) }
        runCurrent()
        assertEquals(old, if (resolved.isCompleted) resolved.await() else null)
        assertFalse(refresh.isCompleted)
        refresh.complete(true)
    }
}
