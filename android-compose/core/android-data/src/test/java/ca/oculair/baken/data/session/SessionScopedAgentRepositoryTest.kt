package ca.oculair.baken.data.session

import ca.oculair.baken.data.local.AgentDao
import ca.oculair.baken.data.local.AgentEntity
import ca.oculair.baken.data.local.ConversationDao
import ca.oculair.baken.data.local.ConversationEntity
import ca.oculair.baken.data.local.ConversationRefreshEntity
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.testutil.FakeAgentApi
import ca.oculair.baken.testutil.FakeConversationApi
import ca.oculair.baken.testutil.FakeModelApi
import ca.oculair.baken.testutil.FakeProjectApi
import ca.oculair.baken.testutil.FakeProviderApi
import ca.oculair.baken.testutil.FakeRunApi
import ca.oculair.baken.testutil.FakeScheduleApi
import ca.oculair.baken.testutil.FakeSettingsRepository
import ca.oculair.baken.testutil.FakeToolApi
import ca.oculair.baken.testutil.TestData
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)

// letta-mobile-g2ff0: tests must wrap DAOs in dagger.Lazy because
// production constructor now takes Lazy<AgentDao> / Lazy<ConversationDao>.
private fun <T> lazyOf(value: T): dagger.Lazy<T> = dagger.Lazy { value }
class SessionScopedAgentRepositoryTest {

    @Test
    fun `agent repository proxy switches state and calls to rebuilt graph`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeApi = FakeAgentApi().apply {
            agents = mutableListOf(TestData.agent(id = "agent-a", name = "Backend A Agent"))
        }
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                agentApi = fakeApi
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val proxy = sessionManager.scopedAgentRepository()

        proxy.refreshAgents()
        advanceUntilIdle()
        assertEquals(AgentId("agent-a"), proxy.agents.value.single().id)

        fakeApi.agents = mutableListOf(TestData.agent(id = "agent-b", name = "Backend B Agent"))
        settingsRepository.activeConfigState.value = sessionTestConfig("backend-b")
        advanceUntilIdle()

        proxy.refreshAgents()
        advanceUntilIdle()

        assertEquals(AgentId("agent-b"), proxy.agents.value.single().id)
        assertNull(proxy.getCachedAgent("agent-a"))
    }

    @Test
    fun `agent repository proxy listAgentSummaries hits slim path not interface default`() = runTest {
        // Fail-on-revert for the SessionScoped interface-default miss: without an
        // override, Hilt's SessionScopedAgentRepository would take
        // IAgentRepository.listAgentSummaries' deriving default (refreshAgents →
        // full listAgents) and never dial listAgentsSlim. Same defect class as
        // listConversationsForAgent on SessionScopedConversationRepository.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeApi = FakeAgentApi().apply {
            agents = mutableListOf(
                TestData.agent(id = "a1", name = "Agent One", description = "first"),
                TestData.agent(id = "a2", name = "Agent Two", description = null),
            )
        }
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                agentApi = fakeApi
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val proxy = sessionManager.scopedAgentRepository()

        val summaries = proxy.listAgentSummaries()
        advanceUntilIdle()

        assertEquals(listOf("a1", "a2"), summaries.map { it.id.value })
        assertEquals(listOf("Agent One", "Agent Two"), summaries.map { it.name })
        assertEquals("first", summaries[0].description)
        assertTrue(fakeApi.calls.contains("listAgentsSlim"))
        assertFalse(fakeApi.calls.contains("listAgents"))
        // Proxy's full-agent cache stays untouched — slim is a separate path.
        assertTrue(proxy.agents.value.isEmpty())
    }
}
