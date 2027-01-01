package ca.oculair.baken.desktop.chat

import ca.oculair.baken.desktop.defaultDesktopBootstrapState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopHomeStartupTest {
    @Test
    fun retryAfterReadyLoadsHome() = runTest {
        var ready = false
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(),
            scope = this,
            rosterProvider = {
                check(ready) { "agent.list native command failed" }
                TEST_ROSTER()
            },
            gatewayFactory = { FakeDesktopChatGateway() },
        )
        controller.start()
        runCurrent()
        assertEquals(DesktopChatConnectionState.Offline, controller.state.value.connectionState)
        assertNotNull(controller.state.value.errorMessage)
        ready = true
        controller.retryConnection()
        runCurrent()
        assertEquals(DesktopChatConnectionState.Live, controller.state.value.connectionState)
        controller.close()
    }

    @Test
    fun remoteHomeReadsRosterOnce() = runTest {
        var requests = 0
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(),
            scope = this,
            rosterProvider = { requests++; TEST_ROSTER() },
            gatewayFactory = { FakeDesktopChatGateway() },
        )
        controller.start()
        runCurrent()
        assertEquals(DesktopChatConnectionState.Live, controller.state.value.connectionState)
        assertEquals(1, requests)
        controller.close()
    }
}
