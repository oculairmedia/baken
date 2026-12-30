package ca.oculair.baken.data.session

import ca.oculair.baken.data.model.backendConnectionStatus

import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.repository.AgentRepositoryTestSource
import ca.oculair.baken.data.repository.cachedAgentRepository
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.Test

class HomeRosterTest {
    private fun status(config: LettaConfig, result: Result<Unit>?) =
        backendConnectionStatus(config, result?.exceptionOrNull(), result?.isSuccess == true)

    private val configurations = listOf(
        LettaConfig(id = "phone", mode = LettaConfig.Mode.LOCAL, serverUrl = ""),
        LettaConfig(id = "paired", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "ws://localhost:4500"),
    )

    private fun offline() = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("offline")) }

    @Test fun resumeAndOfflineReconnectKeepLoadedHome() = runTest {
        configurations.forEach { config ->
            val transport = object : NoOpChannelTransport() {
                override val state = MutableStateFlow<ChannelTransportState>(ChannelTransportState.Idle)
            }
            val source = AgentRepositoryTestSource()
            val repo = cachedAgentRepository(source, transport)
            repo.homeRoster.first { it != null }
            source.listGate = offline()
            assertTrue(status(config, repo.homeRoster.first()) is BackendConnectionStatus.Connected)
            transport.state.value = ChannelTransportState.Connected("server", "session", null)
            repo.refreshError.first { it != null }
            assertTrue(status(config, repo.homeRoster.first()) is BackendConnectionStatus.Connected)
        }
    }

    @Test fun failedFirstReadRecoversFromExternalEmptyRefresh() = runTest {
        configurations.forEach { config ->
            val source = AgentRepositoryTestSource().apply { listGate = offline() }
            val repo = cachedAgentRepository(source)
            val failed = repo.homeRoster.first { it != null }
            assertEquals(BackendConnectionStatus.Failed("offline"), status(config, failed))
            source.listGate = null
            source.roster = emptyList()
            repo.refreshAgents()
            assertTrue(status(config, repo.homeRoster.first()) is BackendConnectionStatus.Connected)
            assertTrue(repo.agents.value.isEmpty())
            assertNull(cachedAgentRepository(source).homeRoster.value)
        }
    }
}
