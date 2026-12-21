package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.data.chat.conversations.ChatTransportCoordinator
import ca.oculair.baken.data.chat.runtime.ChatConnectionState
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.runtime.SESSION_RECONNECT_GRACE_MS
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.WsChatBridge
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.ui.chat.render.ChatTransport
import ca.oculair.baken.ui.chat.render.ChatUiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdminChatTransportCoordinatorTest {
    private val connected = ChannelTransportState.Connected("host", "session", null)
    private val drop = ChannelTransportState.Disconnected(
        0, "liveness_probe_failed: no health.check response in 10000ms x 2", willReconnect = true,
    )
    private val transport = object : NoOpChannelTransport() {
        override val state = MutableStateFlow<ChannelTransportState>(connected)
    }
    private var session = ChatSessionState(connectionState = ChatConnectionState.Live)
    private val ui = MutableStateFlow(ChatUiState())
    private val errors = mutableListOf<String>()
    private var reloads = 0
    private val foreground = MutableStateFlow(true)
    private val liveReply = MutableStateFlow(false)

    @Test
    fun idleBackgroundDropStaysSilentThroughForegroundRecovery() = runTest {
        foreground.value = false
        start()
        emit(drop)
        assertEquals(ChatConnectionState.StreamDisconnected, session.connectionState)
        advanceTimeBy(60_000)
        assertEquals(emptyList<String>(), errors)
        foreground.value = true
        runCurrent()
        emit(connected)
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS + 1)
        assertEquals(emptyList<String>(), errors)
        assertEquals(1, reloads)
    }

    @Test
    fun connectedClearsReportedOutage() = runTest {
        start()
        emit(drop)
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS + 1)
        assertEquals("Connection lost. Check your network and try again.", session.errorMessage)
        emit(connected)
        assertNull(session.errorMessage)
        assertNull(session.statusMessage)
    }

    @Test
    fun foregroundStartsFullGraceEvenWhenRedialAlreadyConnecting() = runTest {
        foreground.value = false
        start()
        emit(drop)
        emit(ChannelTransportState.Connecting(reconnecting = true))
        advanceTimeBy(60_000)
        foreground.value = true
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS - 1)
        emit(drop.copy(reconnectAttempt = 2))
        assertEquals(emptyList<String>(), errors)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("Connection lost. Check your network and try again."), errors)
    }

    @Test
    fun losingLiveReplyInBackgroundCancelsExistingGrace() = runTest {
        liveReply.value = true
        start()
        emit(drop)
        advanceTimeBy(10_000)
        foreground.value = false
        runCurrent()
        liveReply.value = false
        advanceTimeBy(60_000)
        assertEquals(emptyList<String>(), errors)
    }

    @Test
    fun backgroundWithLiveReplyKeepsOriginalDeadline() = runTest {
        liveReply.value = true
        start()
        emit(drop)
        advanceTimeBy(10_000)
        foreground.value = false
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS - 10_000)
        runCurrent()
        assertEquals(1, errors.size)
    }

    @Test
    fun reconnectPreservesUnrelatedSessionFailure() = runTest {
        start()
        emit(drop.copy(willReconnect = false, reason = "Session closed"))
        session = session.copy(errorMessage = "Save failed", statusMessage = "Retry save")
        emit(connected)
        assertEquals("Save failed", session.errorMessage)
        assertEquals("Retry save", session.statusMessage)
    }

    @Test
    fun terminalBackgroundDropIsImmediateAndClearedOnRecovery() = runTest {
        foreground.value = false
        start()
        emit(drop.copy(willReconnect = false, reason = "Session closed"))
        assertEquals("Session closed", session.errorMessage)
        assertEquals("Stream disconnected", session.statusMessage)
        emit(connected)
        assertNull(session.errorMessage)
        assertNull(session.statusMessage)
    }

    private fun TestScope.start() {
        ChatTransportCoordinator(
            backgroundScope, WsChatBridge(transport), ui,
            updateSessionState = { reduce ->
                session = reduce(session)
                session.errorMessage?.let(errors::add)
            },
            onReconnected = { reloads++ },
            foreground = foreground,
            liveReply = liveReply,
        ).startObserving()
        runCurrent()
    }

    private fun TestScope.emit(state: ChannelTransportState) {
        transport.state.value = state
        runCurrent()
    }

    @Test
    fun fastBackgroundRedialIsSilentAndStillRehydrates() = runTest {
        start()
        emit(drop)
        assertEquals(ChatConnectionState.StreamDisconnected, session.connectionState)
        assertNull(session.errorMessage)
        assertNull(session.statusMessage)
        emit(ChannelTransportState.Connecting(reconnecting = true))
        advanceTimeBy(512)
        assertEquals(ChatTransport.WsConnected(false, null), ui.value.transport)
        emit(connected)
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS)
        runCurrent()
        assertEquals(emptyList<String>(), errors)
        assertEquals(1, reloads)
    }

    @Test
    fun repeatedAttemptsDoNotRestartGraceOrDuplicateThePlainError() = runTest {
        start()
        emit(drop)
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS - 1)
        emit(ChannelTransportState.Connecting(reconnecting = true))
        emit(drop.copy(reconnectAttempt = 2))
        assertEquals(emptyList<String>(), errors)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("Connection lost. Check your network and try again."), errors)
        emit(drop.copy(reconnectAttempt = 3))
        emit(drop.copy(willReconnect = false))
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS + 1)
        assertEquals(1, errors.size)
        assertEquals(drop.reason, (transport.state.value as ChannelTransportState.Disconnected).reason)
        emit(connected)
        assertEquals(1, reloads)
    }

    @Test
    fun terminalDropDuringGraceReportsItsOwnReasonAndCodeImmediately() = runTest {
        start()
        emit(drop)
        advanceTimeBy(500)
        emit(ChannelTransportState.Disconnected(4003, "Session closed"))
        assertEquals(listOf("Session closed"), errors)
        assertEquals(ChatTransport.WsDisconnected(4003, "Session closed"), ui.value.transport)
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS)
        assertEquals(listOf("Session closed"), errors)
    }

    @Test
    fun connectedAtDeadlineButConflatedBeforeCollectionAllowsANewGrace() = runTest {
        start()
        // Queue both writes at the deadline, with the timer between them. Only the timer sees Connected.
        launch {
            delay(SESSION_RECONNECT_GRACE_MS)
            transport.state.value = connected
        }
        emit(drop)
        launch {
            delay(SESSION_RECONNECT_GRACE_MS)
            transport.state.value = drop.copy(code = 1006)
        }
        advanceTimeBy(2 * SESSION_RECONNECT_GRACE_MS)
        assertEquals(0, reloads)
        assertEquals(emptyList<String>(), errors)
        runCurrent()
        assertEquals(listOf("Connection lost. Check your network and try again."), errors)
        assertEquals(ChatTransport.WsDisconnected(1006, errors.single()), ui.value.transport)
    }

    @Test
    fun authFailureImmediatelyReplacesGraceAndCancelsPendingError() = runTest {
        start()
        emit(drop)
        emit(ChannelTransportState.Disconnected(4001, "Unauthorized", isAuthFailure = true))
        assertEquals(listOf("Unauthorized"), errors)
        advanceTimeBy(SESSION_RECONNECT_GRACE_MS + 1)
        assertEquals(1, errors.size)
    }
}
