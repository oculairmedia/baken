package com.letta.mobile.data.channel.notification

import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.notify.AttentionDecision
import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.notify.AttentionGate
import com.letta.mobile.data.notify.AttentionPrefs
import com.letta.mobile.data.notify.AttentionSuppression
import com.letta.mobile.data.presence.ConversationRunState
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.runtime.ApprovalRelay
import com.letta.mobile.data.runtime.PendingApprovalDetails
import com.letta.mobile.data.session.SessionGraph
import com.letta.mobile.data.session.SessionManager
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.transport.api.IChannelTransport
import dagger.Lazy
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationSessionsTest {
    @Test
    fun liveAndPushedApprovalsShareTheVerifiedHostIdentityAcrossGraphSwitches() = runTest {
        val first = GraphFixture("a")
        val second = GraphFixture("b")
        val graphs = MutableStateFlow(first.graph)
        val active = MutableStateFlow<LettaConfig?>(first.config)
        val saved = MutableStateFlow(listOf(first.config, second.config))
        val manager = mockk<SessionManager> {
            every { currentGraph } returns graphs
            every { current } answers { graphs.value }
        }
        val settings = mockk<ISettingsRepository> {
            every { activeConfig } returns active
            every { configs } returns saved
        }
        val sessions = NotificationSessions(Lazy { manager }, settings)
        val gate = AttentionGate(prefs = { AttentionPrefs() }, focus = { false })
        val live = mutableListOf<Pair<AttentionEvent.ApprovalNeeded, AttentionDecision>>()
        val legacy = MutableStateFlow<Map<String, ConversationRunState>>(emptyMap())
        backgroundScope.launch { sessions.approvals(legacy).collect { live += it to gate.decide(it) } }
        runCurrent()

        val pushed = AttentionEvent.ApprovalNeeded("agent", "conversation", "request", "Read", first.host)
        assertTrue(gate.decide(pushed) is AttentionDecision.Post)
        first.frames.emit(frame())
        runCurrent()
        assertEquals(pushed, live.single().first)
        assertEquals(AttentionDecision.Suppress(AttentionSuppression.Duplicate), live.single().second)

        active.value = second.config
        first.frames.emit(frame())
        runCurrent()
        assertEquals("the former graph cannot post after the active host changes", 1, live.size)

        graphs.value = second.graph
        runCurrent()
        second.frames.emit(frame())
        runCurrent()
        assertEquals(second.host, live.last().first.hostId)
        assertTrue(live.last().second is AttentionDecision.Post)
        assertEquals(
            AttentionDecision.Suppress(AttentionSuppression.Duplicate),
            gate.decide(pushed.copy(hostId = second.host)),
        )
    }

    private class GraphFixture(id: String) {
        val host = id.repeat(64)
        val config = LettaConfig("config-$id", LettaConfig.Mode.SELF_HOSTED, "iroh://$host")
        val frames = MutableSharedFlow<ServerFrame>(extraBufferCapacity = 4)
        private val transport = mockk<IChannelTransport> {
            every { hostNodeId } returns host
            every { state } returns MutableStateFlow(ChannelTransportState.Connected(host, "session", null))
            every { events } returns frames
            every { hostCapabilities } returns setOf(ApprovalRelay.CAPABILITY)
        }
        val graph = mockk<SessionGraph> {
            every { channelTransport } returns transport
            every { capturedConfig } returns config
        }
    }

    private fun frame() = ServerFrame.PendingApprovalsUpdated(
        agentId = "agent",
        conversationId = "conversation",
        approvals = ApprovalRelay.encodeApprovals(listOf(PendingApprovalDetails("request", "tool", "Read"))),
    )
}
