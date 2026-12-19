package ca.oculair.baken.data.session

import ca.oculair.baken.data.repository.api.IProjectRepository
import ca.oculair.baken.data.local.AgentDao
import ca.oculair.baken.data.local.AgentEntity
import ca.oculair.baken.data.local.ConversationDao
import ca.oculair.baken.data.local.ConversationEntity
import ca.oculair.baken.data.local.ConversationRefreshEntity
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.model.ProjectSummary
import ca.oculair.baken.testutil.FakeAgentApi
import ca.oculair.baken.testutil.FakeConversationApi
import ca.oculair.baken.testutil.FakeModelApi
import ca.oculair.baken.testutil.FakeProjectApi
import ca.oculair.baken.testutil.FakeProviderApi
import ca.oculair.baken.testutil.FakeRunApi
import ca.oculair.baken.testutil.FakeScheduleApi
import ca.oculair.baken.testutil.FakeSettingsRepository
import ca.oculair.baken.testutil.FakeToolApi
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
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)

// letta-mobile-g2ff0: tests must wrap DAOs in dagger.Lazy because
// production constructor now takes Lazy<AgentDao> / Lazy<ConversationDao>.
private fun <T> lazyOf(value: T): dagger.Lazy<T> = dagger.Lazy { value }
class SessionScopedProjectRepositoryTest {

    @Test
    fun `project repository proxy switches cache to rebuilt graph`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeProjectApi = FakeProjectApi().apply {
            projects = mutableListOf(sampleProject("project-a", "Backend A"))
        }
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                projectApi = fakeProjectApi
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val projectProxy = sessionManager.sessionScoped(IProjectRepository::class) { it.projectRepository }

        projectProxy.refreshProjects()
        advanceUntilIdle()
        assertEquals(listOf("project-a"), projectProxy.projects.value.map { it.identifier })
        assertTrue(projectProxy.hasFreshProjects(maxAgeMs = 60_000))

        fakeProjectApi.projects = mutableListOf(sampleProject("project-b", "Backend B"))
        settingsRepository.activeConfigState.value = sessionTestConfig("backend-b")
        advanceUntilIdle()

        assertEquals(emptyList<String>(), projectProxy.projects.value.map { it.identifier })
        assertTrue(!projectProxy.hasFreshProjects(maxAgeMs = 60_000))

        projectProxy.refreshProjects()
        advanceUntilIdle()

        assertEquals(listOf("project-b"), projectProxy.projects.value.map { it.identifier })
        assertEquals("Backend B", projectProxy.getProject("project-b").name)
    }

    private fun sampleProject(identifier: String, name: String) = ProjectSummary(
        identifier = identifier,
        name = name,
    )
}
