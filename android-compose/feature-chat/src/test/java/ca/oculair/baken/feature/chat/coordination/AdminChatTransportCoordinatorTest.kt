package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.data.chat.runtime.ChatConnectionState
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.WsChatBridge
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.ui.chat.render.ChatTransport
import ca.oculair.baken.ui.chat.render.ChatUiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdminChatTransportCoordinatorTest {
    @Test
    fun transientProbeMissShowsRecoveryNotAnErrorBeforeTheFastRedial() = runTest {
        val transport = object : NoOpChannelTransport() {
            override val state = MutableStateFlow<ChannelTransportState>(ChannelTransportState.Idle)
        }
        var session = ChatSessionState()
        val ui = MutableStateFlow(ChatUiState())
        var reloads = 0
        AdminChatTransportCoordinator(
            backgroundScope, WsChatBridge(transport), ui,
            updateSessionState = { session = it(session) },
            onReconnected = { reloads++ },
        ).startObserving()
        val diagnostic = "liveness_probe_failed: no health.check response in 10000ms x 2"
        transport.state.value = ChannelTransportState.Disconnected(0, diagnostic, willReconnect = true)
        runCurrent()
        assertEquals(ChatConnectionState.StreamDisconnected, session.connectionState)
        assertEquals("Reconnecting…", session.statusMessage)
        assertNull(session.errorMessage)
        assertEquals(ChatTransport.WsDisconnected(0, "Reconnecting…"), ui.value.transport)
        transport.state.value = ChannelTransportState.Connected("host", "new", null)
        runCurrent()
        assertEquals(1, reloads)
        transport.state.value = ChannelTransportState.Disconnected(4001, "Unauthorized", isAuthFailure = true)
        runCurrent()
        assertEquals("Unauthorized", session.errorMessage)
        assertEquals("Authentication failed", session.statusMessage)
    }
}
