package com.letta.mobile.data.repository

import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.model.SubagentStatus
import com.letta.mobile.data.repository.api.SubagentParentScope
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.transport.api.IChannelTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class VStreamTimeoutSmokeTest {
    private val parentScope = SubagentParentScope("agent-parent", "default")
    private fun running(toolCallId: String): SubagentEntry = SubagentEntry(
        toolCallId = toolCallId, description = "t", subagentType = "general-purpose",
        status = SubagentStatus.RUNNING, taskId = null, subagentAgentId = null,
        parentRunId = "run-1", parentAgentId = "agent-parent", parentConversationId = "default",
        startedAt = "2026-06-01T00:00:00Z",
    )
    private fun list(subagents: List<SubagentEntry>) = ServerFrame.SubagentListResponse(
        id = "r", ts = "t", requestId = "r1", success = true, subagents = subagents,
    )
    private class Stub(val listResponse: ServerFrame.SubagentListResponse) : IChannelTransport {
        private val _state = MutableStateFlow<ChannelTransportState>(
            ChannelTransportState.Connected(serverId = "srv", sessionId = "sess", deviceId = "dev")
        )
        val eventsFlow = MutableSharedFlow<ServerFrame>(replay = 0, extraBufferCapacity = 16)
        private val _frameEvents = MutableSharedFlow<com.letta.mobile.data.transport.TransportFrameEvent>(replay = 0, extraBufferCapacity = 16)
        override val state: StateFlow<ChannelTransportState> = _state
        override val events: SharedFlow<ServerFrame> = eventsFlow.asSharedFlow()
        override val frameEvents: SharedFlow<com.letta.mobile.data.transport.TransportFrameEvent> = _frameEvents.asSharedFlow()
        override suspend fun connect(baseShimUrl: String, token: String, deviceId: String, clientVersion: String) = Unit
        override fun send(agentId: String, conversationId: String, text: String, otid: String?, contentParts: kotlinx.serialization.json.JsonArray?, startNewConversation: Boolean): Boolean = false
        override fun cancel(conversationId: String): Boolean = false
        override fun bye(): Boolean = false
        override suspend fun disconnect() = Unit
        override fun sendA2uiAction(action: com.letta.mobile.data.a2ui.A2uiAction) = throw UnsupportedOperationException()
        override fun subscribe(runId: String, cursor: Long): Boolean = false
        override suspend fun sendCronList(agentId: String?, conversationId: String?, timeoutMs: Long) = throw UnsupportedOperationException()
        override suspend fun sendCronAdd(agentId: String, name: String, description: String, prompt: String, recurring: Boolean, cron: String?, every: String?, at: String?, timezone: String?, conversationId: String?, timeoutMs: Long) = throw UnsupportedOperationException()
        override suspend fun sendCronGet(taskId: String, timeoutMs: Long) = throw UnsupportedOperationException()
        override suspend fun sendCronDelete(taskId: String, timeoutMs: Long) = throw UnsupportedOperationException()
        override suspend fun sendCronDeleteAll(agentId: String, timeoutMs: Long) = throw UnsupportedOperationException()
        override suspend fun sendSubagentList(all: Boolean, timeoutMs: Long) = listResponse
        override suspend fun sendSubagentTodos(toolCallId: String, timeoutMs: Long) = throw UnsupportedOperationException()
    }

    @Test
    fun `flip`() = runTest {
        var now = 1_000L
        val transport = Stub(list(listOf(running("t1"))))
        val repo = SubagentRepository(transport, backgroundScope, clock = { now })
        repo.activeSubagentsFlow(parentScope).first { it.isNotEmpty() }
        now += 121_000L
        advanceTimeBy(31_000L)
        runCurrent()
        val after = withTimeout(2.seconds) { repo.activeSubagentsFlow(parentScope).first { it.isNotEmpty() } }
        assertEquals(SubagentStatus.FAILED, after.single().status)
        assertEquals("stream_timeout", after.single().failureReason)
        assertTrue(after.single().failureReason == "stream_timeout")
    }

    @Test
    fun `happy`() = runTest {
        var now = 1_000L
        val transport = Stub(list(listOf(running("t1"))))
        val repo = SubagentRepository(transport, backgroundScope, clock = { now })
        repo.activeSubagentsFlow(parentScope).first { it.isNotEmpty() }
        repeat(5) {
            now += 30_000L
            advanceTimeBy(30_000L)
            runCurrent()
            transport.eventsFlow.tryEmit(ServerFrame.SubagentsUpdated(
                id = "tick", ts = "t", reason = "registry-gap", subagent = null,
                subagentsActive = listOf(running("t1")), at = "t",
            ))
        }
        advanceTimeBy(31_000L); runCurrent()
        val kept = repo.currentActiveSubagents(parentScope).single()
        assertEquals(SubagentStatus.RUNNING, kept.status)
        assertNull(kept.failureReason)
    }
}
