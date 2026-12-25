package ca.oculair.baken.feature.chat

import ca.oculair.baken.data.chat.stop.RunningReplyStop
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.ConversationRepository
import ca.oculair.baken.data.transport.BridgeTurnStatus
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.WsChatBridge
import ca.oculair.baken.data.transport.WsConnectionState
import ca.oculair.baken.data.transport.WsTimelineEvent
import ca.oculair.baken.feature.chat.coordination.ChatClientVersionProvider
import ca.oculair.baken.feature.chat.coordination.WsChatSendCoordinator
import ca.oculair.baken.testutil.FakeTimelineExternalTransportWriter
import ca.oculair.baken.ui.chat.render.ChatUiState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** letta-mobile-1n5py: sends during a busy turn queue behind it, through the Android binding. */
@OptIn(ExperimentalCoroutinesApi::class)
class WsChatSendCoordinatorQueueTest {

    @Test
    fun `busy send is queued without a row and runs after turn done`() = runTest {
        val rig = QueueRig(this, BridgeScript(sendResults = listOf(false, true)))

        rig.coordinator.send("hello").join()
        runCurrent()

        assertNull(rig.uiState.value.error)
        assertTrue(rig.composerCleared)
        assertTrue(rig.uiState.value.isStreaming)
        assertTrue(rig.timeline.externalLocals.isEmpty())
        assertEquals(listOf("hello"), rig.visibleQueueTexts())

        rig.finishTurn(BridgeTurnStatus.Completed)

        rig.verifySent("hello", times = 2)
        assertEquals("hello", rig.timeline.externalLocals.single().content)
        assertTrue(rig.uiState.value.sendQueue.isEmpty)
    }

    @Test
    fun `busy sends queue without a limit and never raise an error`() = runTest {
        val rig = QueueRig(this, BridgeScript(sendResults = listOf(false)))

        repeat(25) { index -> rig.coordinator.send("message-$index").join() }
        runCurrent()

        assertNull(rig.uiState.value.error)
        assertEquals((0 until 25).map { "message-$it" }, rig.visibleQueueTexts())
        assertTrue(rig.timeline.externalLocals.isEmpty())
    }

    @Test
    fun `disconnect pauses queued sends instead of dropping them`() = runTest {
        val rig = QueueRig(this, BridgeScript(sendResults = listOf(false)))
        rig.coordinator.send("one").join()
        rig.coordinator.send("two").join()

        rig.coordinator.handleEvent(WsTimelineEvent.Disconnected(code = 1006, reason = "network lost"))
        advanceUntilIdle()
        runCurrent()

        assertEquals("network lost", rig.uiState.value.error)
        assertEquals(false, rig.uiState.value.isStreaming)
        assertTrue(rig.timeline.failedLocals.isEmpty())
        assertTrue(rig.uiState.value.sendQueue.paused)
        assertEquals(listOf("one", "two"), rig.visibleQueueTexts())
    }

    @Test
    fun `stop pauses only the active conversation queue`() = runTest {
        val rig = QueueRig(this, BridgeScript(sendResults = listOf(false)), activeConversation = "conv-a")
        rig.coordinator.send("one").join()
        rig.activeConversation = "conv-b"
        rig.coordinator.send("two").join()

        rig.activeConversation = "conv-a"
        rig.coordinator.sendQueue.holdForStop(QueueConversationId("conv-a"))(true)
        advanceUntilIdle()

        assertEquals(true, rig.queueOf("conv-a")?.paused)
        assertEquals(false, rig.queueOf("conv-b")?.paused)
        assertTrue(rig.timeline.failedLocals.isEmpty())
    }

    @Test
    fun `a rejected stop leaves the queue running into the next turn`() = runTest {
        val rig = QueueRig(
            this,
            BridgeScript(sendResults = listOf(false, true)),
            activeConversation = "conv-a",
        )
        rig.coordinator.send("one").join()

        rig.coordinator.sendQueue.holdForStop(QueueConversationId("conv-a"))(false)
        advanceUntilIdle()
        assertEquals(false, rig.queueOf("conv-a")?.paused)

        rig.finishTurn(BridgeTurnStatus.Completed)

        rig.verifySent("one", times = 2, conversationId = "conv-a")
    }

    @Test
    fun `send now uses exact stop and runs the chosen message first`() = runTest {
        val rig = QueueRig(this, BridgeScript(sendResults = listOf(false)))
        rig.coordinator.send("first").join()
        rig.coordinator.send("second").join()
        runCurrent()
        val second = rig.uiState.value.sendQueue.items.last()

        rig.coordinator.sendQueue.sendNow(second.id).join()
        runCurrent()
        assertEquals(listOf("conv-1"), rig.exactStops)
        assertEquals(listOf("second", "first"), rig.visibleQueueTexts())

        every { rig.bridge.send(any(), any(), any(), any(), any(), any()) } returns true
        rig.finishTurn(BridgeTurnStatus.Cancelled)

        assertEquals("second", rig.timeline.externalLocals.single().content)
        assertEquals(listOf("first"), rig.visibleQueueTexts())
    }

    @Test
    fun `a refused send now keeps the message and says so`() = runTest {
        val rig = QueueRig(this, BridgeScript(sendResults = listOf(false), exactStop = RunningReplyStop.Refused))
        rig.coordinator.send("first").join()
        runCurrent()

        rig.coordinator.sendQueue.sendNow(rig.uiState.value.sendQueue.items.single().id).join()
        runCurrent()

        assertEquals(listOf("first"), rig.visibleQueueTexts())
        assertEquals("Could not stop this reply.", rig.uiState.value.error)
    }

    /** How the fake bridge answers: send acceptance in order, and whether a Stop is accepted. */
    private data class BridgeScript(
        val sendResults: List<Boolean>,
        val exactStop: RunningReplyStop = RunningReplyStop.Accepted,
    )

    /** One coordinator over a scripted bridge whose turn stays live until [finishTurn]. */
    private class QueueRig(
        private val scope: TestScope,
        script: BridgeScript,
        var activeConversation: String = "conv-1",
    ) {
        var busy = true
        var composerCleared = false
        val timeline = FakeTimelineExternalTransportWriter()
        val uiState = MutableStateFlow(ChatUiState(agentName = "Agent"))
        val bridge: WsChatBridge = scriptedBridge(script) { busy }
        val exactStops = mutableListOf<String>()
        val coordinator = WsChatSendCoordinator(
            scope = scope.backgroundScope,
            agentId = AGENT,
            activeConfig = { CONFIG },
            wsChatBridge = bridge,
            timelineRepository = timeline,
            conversationRepository = conversationRepository(),
            uiState = uiState,
            clearComposerAfterSend = { composerCleared = true },
            activeConversationId = { activeConversation },
            setActiveConversationId = {},
            startTimelineObserver = {},
            clientVersionProvider = CLIENT_VERSION,
        ).also {
            it.stopRunningReply = { conversation ->
                exactStops += conversation.value
                script.exactStop
            }
        }

        fun visibleQueueTexts(): List<String> = uiState.value.sendQueue.items.map { it.text }

        fun queueOf(conversationId: String) = coordinator.sendQueue.state.value[QueueConversationId(conversationId)]

        /** The running turn ends and the transport retires it. */
        suspend fun finishTurn(status: BridgeTurnStatus) {
            busy = false
            coordinator.handleEvent(WsTimelineEvent.TurnDone(turnId = "turn-1", runId = "run-1", status = status))
            scope.advanceUntilIdle()
            scope.runCurrent()
        }

        fun verifySent(text: String, times: Int, conversationId: String = "conv-1") {
            verify(exactly = times) {
                bridge.send(
                    agentId = AGENT,
                    conversationId = conversationId,
                    text = text,
                    otid = any(),
                    attachments = emptyList(),
                )
            }
        }
    }

    private companion object {
        const val AGENT = "agent-1"
        val CONFIG = LettaConfig(
            id = "shim",
            mode = LettaConfig.Mode.SELF_HOSTED,
            serverUrl = "http://localhost:8291",
            accessToken = "token",
        )
        val CLIENT_VERSION = object : ChatClientVersionProvider {
            override val clientVersion: String = "letta-mobile/test (android)"
        }

        fun scriptedBridge(script: BridgeScript, busy: () -> Boolean): WsChatBridge = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(ChannelTransportState.Connected("server-1", "sess-1", "android-letta-mobile"))
            every { events } returns emptyFlow()
            every { redialWhileTurnActive } returns emptyFlow()
            every { isConnected() } returns true
            coEvery { awaitConnected() } returns WsConnectionState.Connected(a2uiEnabled = false, catalog = null)
            every { send(any(), any(), any(), any(), any(), any()) } returnsMany script.sendResults
            every { hasActiveChatTurn(any()) } answers { busy() }
        }

        fun conversationRepository(): ConversationRepository = mockk(relaxed = true) {
            coEvery { createConversation(AgentId(AGENT), any()) } returns Conversation(
                id = ca.oculair.baken.data.model.ConversationId("conv-default-agent-1"),
                agentId = AgentId(AGENT),
                createdAt = "1970-01-01T00:00:00Z",
                updatedAt = "1970-01-01T00:00:00Z",
                lastMessageAt = "1970-01-01T00:00:00Z",
            )
        }
    }
}
