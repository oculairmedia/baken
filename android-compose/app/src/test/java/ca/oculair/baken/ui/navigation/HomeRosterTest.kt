package ca.oculair.baken.ui.navigation

import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.transport.ChannelTransportState
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRosterTest {
    private val configurations = listOf(
        LettaConfig(id = "phone", mode = LettaConfig.Mode.LOCAL, serverUrl = ""),
        LettaConfig(id = "paired", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "ws://localhost:4500"),
    )

    @Test fun emptyRosterIsLoaded() = runTest {
        configurations.forEach { config ->
            val states = homeRoster(flowOf(ChannelTransportState.Idle)) { }.toList()
            assertTrue(states.last().status(config, null) is BackendConnectionStatus.Connected)
        }
    }

    @Test fun failedReadOffersRetry() = runTest {
        configurations.forEach { config ->
            val states = homeRoster(flowOf(ChannelTransportState.Idle)) { error("offline") }.toList()
            assertEquals(BackendConnectionStatus.Failed("offline"), states.last().status(config, null))
        }
    }

    @Test fun readyAfterFailureRefreshesOnce() = runTest {
        val ready = ChannelTransportState.Connected("host", "session", null)
        configurations.forEach { config ->
            var reads = 0
            val events = flowOf(ChannelTransportState.Idle, ChannelTransportState.Connecting(), ready, ready)
            val states = homeRoster(events) { if (++reads == 1) error("offline") }.toList()
            assertEquals(2, reads)
            assertTrue(states.last().status(config, null) is BackendConnectionStatus.Connected)
        }
    }
}
