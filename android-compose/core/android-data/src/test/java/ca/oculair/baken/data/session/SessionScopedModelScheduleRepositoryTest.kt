package ca.oculair.baken.data.session

import ca.oculair.baken.data.repository.api.IScheduleRepository
import ca.oculair.baken.data.repository.api.IModelRepository
import ca.oculair.baken.data.model.EmbeddingModel
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.model.ScheduleDefinition
import ca.oculair.baken.data.model.ScheduleMessage
import ca.oculair.baken.data.model.SchedulePayload
import ca.oculair.baken.data.model.ScheduledMessage
import ca.oculair.baken.testutil.FakeModelApi
import ca.oculair.baken.testutil.FakeScheduleApi
import ca.oculair.baken.testutil.FakeSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionScopedModelScheduleRepositoryTest {

    @Test
    fun `model repository proxy clears account scoped caches when token changes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeModelApi = FakeModelApi().apply {
            llmModels = mutableListOf(sampleLlmModel("llm-a"))
            embeddingModels = mutableListOf(sampleEmbeddingModel("embedding-a"))
        }
        val accountA = sessionTestConfig("shared-backend").copy(accessToken = "account-a")
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = accountA)
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                this.modelApi = fakeModelApi
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val modelProxy = sessionManager.sessionScoped(IModelRepository::class) { it.modelRepository }

        modelProxy.refreshLlmModels()
        modelProxy.refreshEmbeddingModels()
        advanceUntilIdle()
        assertEquals(listOf("llm-a"), modelProxy.llmModels.value.map { it.id })
        assertEquals(listOf("embedding-a"), modelProxy.embeddingModels.value.map { it.id })

        fakeModelApi.llmModels = mutableListOf(sampleLlmModel("llm-b"))
        fakeModelApi.embeddingModels = mutableListOf(sampleEmbeddingModel("embedding-b"))
        settingsRepository.activeConfigState.value = accountA.copy(accessToken = "account-b")
        advanceUntilIdle()

        assertEquals(emptyList<String>(), modelProxy.llmModels.value.map { it.id })
        assertEquals(emptyList<String>(), modelProxy.embeddingModels.value.map { it.id })

        modelProxy.refreshLlmModels()
        modelProxy.refreshEmbeddingModels()
        advanceUntilIdle()

        assertEquals(listOf("llm-b"), modelProxy.llmModels.value.map { it.id })
        assertEquals(listOf("embedding-b"), modelProxy.embeddingModels.value.map { it.id })
    }

    @Test
    fun `schedule repository proxy switches caches to rebuilt graph`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeScheduleApi = FakeScheduleApi().apply {
            schedules["agent-1"] = mutableListOf(sampleScheduledMessage("schedule-a"))
        }
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                this.scheduleApi = fakeScheduleApi
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val scheduleProxy = sessionManager.sessionScoped(IScheduleRepository::class) { it.scheduleRepository }

        scheduleProxy.refreshSchedules("agent-1")
        advanceUntilIdle()
        assertEquals(listOf("schedule-a"), scheduleProxy.getSchedules("agent-1").first().map { it.id })

        fakeScheduleApi.schedules["agent-1"] = mutableListOf(sampleScheduledMessage("schedule-b"))
        settingsRepository.activeConfigState.value = sessionTestConfig("backend-b")
        advanceUntilIdle()

        assertEquals(emptyList<String>(), scheduleProxy.getSchedules("agent-1").first().map { it.id })

        scheduleProxy.refreshSchedules("agent-1")
        advanceUntilIdle()

        assertEquals(listOf("schedule-b"), scheduleProxy.getSchedules("agent-1").first().map { it.id })
    }

    private fun sampleLlmModel(id: String) = LlmModel(
        id = id,
        name = id,
        providerType = "openai",
    )

    private fun sampleEmbeddingModel(id: String) = EmbeddingModel(
        id = id,
        name = id,
        providerType = "openai",
    )

    private fun sampleScheduledMessage(id: String) = ScheduledMessage(
        id = id,
        agentId = "agent-1",
        message = SchedulePayload(
            messages = listOf(ScheduleMessage(content = "hello", role = "user")),
        ),
        schedule = ScheduleDefinition(type = "one-time", scheduledAt = 1_700_000_000.0),
    )
}
