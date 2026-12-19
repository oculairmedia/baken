package ca.oculair.baken.data.session

import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.local.AgentDao
import ca.oculair.baken.data.local.AgentEntity
import ca.oculair.baken.data.local.ConversationDao
import ca.oculair.baken.data.local.ConversationEntity
import ca.oculair.baken.data.local.ConversationRefreshEntity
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
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)

// letta-mobile-g2ff0: tests must wrap DAOs in dagger.Lazy because
// production constructor now takes Lazy<AgentDao> / Lazy<ConversationDao>.
private fun <T> lazyOf(value: T): dagger.Lazy<T> = dagger.Lazy { value }
class SessionScopedConversationRepositoryTest {

    @Test
    fun `conversation repository proxy switches caches to rebuilt graph`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeConversationApi = FakeConversationApi().apply {
            conversations = mutableListOf(TestData.conversation(id = "conv-a", agentId = "agent-1", summary = "Backend A"))
        }
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                conversationApi = fakeConversationApi
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val proxy = sessionManager.sessionScoped(IConversationRepository::class) { it.conversationRepository }

        proxy.refreshConversations("agent-1")
        advanceUntilIdle()
        assertEquals(listOf("conv-a"), proxy.getCachedConversations("agent-1").map { it.id.value })

        fakeConversationApi.conversations = mutableListOf(
            TestData.conversation(id = "conv-b", agentId = "agent-1", summary = "Backend B"),
        )
        settingsRepository.activeConfigState.value = sessionTestConfig("backend-b")
        advanceUntilIdle()

        proxy.refreshConversations("agent-1")
        advanceUntilIdle()

        assertEquals(listOf("conv-b"), proxy.getCachedConversations("agent-1").map { it.id.value })
    }
}
