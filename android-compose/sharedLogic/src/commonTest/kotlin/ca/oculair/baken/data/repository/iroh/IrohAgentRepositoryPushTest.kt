package ca.oculair.baken.data.repository.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.timeline.TimelineTransportHttpException
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

/** Desktop's roster follows Meridian's `agent_updated` pushes, like Android's CachedAgentRepository. */
@OptIn(ExperimentalCoroutinesApi::class)
class IrohAgentRepositoryPushTest {
    private class PushingTransport : NoOpChannelTransport() {
        val pushes = MutableSharedFlow<ServerFrame>(extraBufferCapacity = 8)
        val connection = MutableStateFlow<ChannelTransportState>(ChannelTransportState.Connected("server", "session", "device"))
        val calls = mutableListOf<String>()
        var agents = mutableMapOf("agent-1" to "Old", "agent-2" to "Two")

        /** When set, agent.list answers with the roster as it was when the call started, after this opens. */
        var listGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        var endpoint = "ab".repeat(32)
        override val hostNodeId get() = endpoint
        var missingPage: Int? = null
        var afterPage: ((Int) -> Unit)? = null

        override val events = pushes
        override val state = connection

        override suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
            calls += "$method $path"
            val result = when (method) {
                "agent.get" -> path.substringAfterLast('/').let { id -> agents[id]?.let { """{"id":"$id","name":"$it"}""" } }
                "agent.list" -> {
                    val offset = path.substringAfter("offset=").toInt()
                    val limit = path.substringAfter("limit=").substringBefore('&').toInt()
                    if (offset == missingPage) return AppServerInboundFrame.AdminRpcResponse("req", success = true)
                    val rows = agents.entries.drop(offset).take(limit).joinToString(",", "[", "]") { (id, name) ->
                        """{"id":"$id","name":"$name"}"""
                    }
                    listGate?.await()
                    afterPage?.invoke(offset)
                    rows
                }
                else -> null
            }
            return AppServerInboundFrame.AdminRpcResponse(
                requestId = "req",
                success = result != null,
                result = result?.let { Json.parseToJsonElement(it) },
                error = if (result == null) "not found" else null,
            )
        }
    }

    private fun push(id: String, reason: String) =
        ServerFrame.AgentUpdated(id = "agent-updated-$id", ts = "2026-09-15T21:00:00Z", agentId = id, reason = reason)

    @Test
    fun missingFirstOrLaterPagePreservesTheRosterButAnEmptyArrayClearsIt() = runTest {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) })
        repository.refreshAgents()
        val original = repository.agents.value
        transport.agents.clear()
        repeat(26) { transport.agents["new-$it"] = "New $it" }

        for (offset in listOf(0, 25)) {
            transport.missingPage = offset
            val failure = assertFailsWith<TimelineTransportHttpException> { repository.refreshAgents() }
            assertEquals(502, failure.code)
            assertEquals(original, repository.agents.value)
            assertEquals(failure, repository.refreshError.value)
        }

        transport.missingPage = null
        transport.agents.clear()
        repository.refreshAgents()
        assertEquals(emptyList(), repository.agents.value)
        assertNull(repository.refreshError.value)
    }

    @Test
    fun aDisconnectBeforeTheReplyCannotReplaceTheLastCompleteRoster() = runTest {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) })
        repository.refreshAgents()
        val original = repository.agents.value
        transport.agents.clear()
        transport.afterPage = { transport.connection.value = ChannelTransportState.Disconnected(1006, "network") }

        assertFailsWith<IllegalStateException> { repository.refreshAgents() }
        assertEquals(original, repository.agents.value)
    }

    @Test
    fun aDifferentHostCannotSupplyTheNextPageEvenWithTheSameSessionLabel() = runTest {
        val transport = PushingTransport()
        repeat(26) { transport.agents["new-$it"] = "New $it" }
        transport.afterPage = { offset -> if (offset > 0) transport.endpoint = "cd".repeat(32) }
        val directory = IrohAdminRpcAgentDirectory(transport)
        assertFailsWith<IllegalStateException> { directory.listAgents() }
    }

    @Test
    fun sameEndpointRedialDiscardsThePreviousConnectionPages() = runTest {
        val transport = PushingTransport()
        repeat(26) { transport.agents["new-$it"] = "New $it" }
        transport.afterPage = { offset ->
            if (offset == 25) {
                transport.connection.value = ChannelTransportState.Connected("server", "session", "device", connectionEpoch = 2)
            }
        }
        val directory = IrohAdminRpcAgentDirectory(transport)
        assertFailsWith<IllegalStateException> { directory.listAgents() }

        // The new session only grants access to one agent.
        transport.agents = mutableMapOf("agent-2" to "Two")
        assertEquals(listOf("agent-2"), directory.listAgents().map { it.id.value })
    }

    @Test
    fun aFailedDetailReadNeverFallsBackToTheCachedListRow() = runTest(UnconfinedTestDispatcher()) {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) })
        repository.refreshAgents()
        transport.agents.remove("agent-1")
        transport.calls.clear()

        assertFailsWith<NoSuchElementException> { repository.getFreshAgent(AgentId("agent-1"), force = true) }
        assertEquals("Old", repository.getCachedAgent(AgentId("agent-1"))?.name)
        assertEquals(listOf("agent.get /v1/agents/agent-1"), transport.calls)
    }

    @Test
    fun anUpdatePushRefetchesOnlyThatAgent() = runTest(UnconfinedTestDispatcher()) {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) }, transport = transport, scope = backgroundScope)
        repository.refreshAgents()
        transport.calls.clear()

        transport.agents["agent-1"] = "Renamed on another device"
        transport.pushes.emit(push("agent-1", "updated"))

        assertEquals("Renamed on another device", repository.getCachedAgent(AgentId("agent-1"))?.name)
        assertEquals(listOf("agent.get /v1/agents/agent-1"), transport.calls)
    }

    @Test
    fun aDeletePushDropsTheAgentWithoutAFetch() = runTest(UnconfinedTestDispatcher()) {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) }, transport = transport, scope = backgroundScope)
        repository.refreshAgents()
        transport.calls.clear()

        transport.pushes.emit(push("agent-2", "deleted"))

        assertNull(repository.getCachedAgent(AgentId("agent-2")))
        assertEquals(emptyList(), transport.calls)
    }

    @Test
    fun repeatedDropsShareOneRosterReadAndReconcileTheSettledLink() = runTest(UnconfinedTestDispatcher()) {
        val transport = PushingTransport()
        val repository = IrohAgentRepository({ IrohAdminRpcAgentDirectory(transport) }, transport, backgroundScope)
        repository.refreshAgents()
        transport.calls.clear()
        repeat(5) { index ->
            transport.connection.value = ChannelTransportState.Disconnected(1006, "network")
            transport.agents["agent-1"] = "Offline $index"
            transport.connection.value = ChannelTransportState.Connected("server", "session", "device")
            delay(3.seconds)
        }
        assertEquals(1, transport.calls.size, "five rapid reconnects share one leading roster read")
        assertEquals("Offline 0", repository.getCachedAgent(AgentId("agent-1"))?.name)
        delay(16.seconds)
        assertEquals(2, transport.calls.size, "the final connection reconciles missed pushes")
        assertEquals("Offline 4", repository.getCachedAgent(AgentId("agent-1"))?.name)
    }

    @Test
    fun reconnectingRefreshesTheWholeRosterSincePushesWereMissed() = runTest(UnconfinedTestDispatcher()) {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) }, transport = transport, scope = backgroundScope)
        repository.refreshAgents()

        transport.connection.value = ChannelTransportState.Disconnected(code = 1006, reason = "network")
        transport.agents["agent-3"] = "Created while offline"
        transport.connection.value = ChannelTransportState.Connected("server", "session", "device")

        assertEquals("Created while offline", repository.getCachedAgent(AgentId("agent-3"))?.name)
    }

    @Test
    fun aPushDuringAFullRefreshIsNotOverwrittenByTheOlderRoster() = runTest(UnconfinedTestDispatcher()) {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) }, transport = transport, scope = backgroundScope)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        transport.listGate = gate
        // The full refresh reads the roster ("Old") and is held in flight...
        val refresh = backgroundScope.async { repository.refreshAgents() }
        // ...while the agent is renamed elsewhere and the push arrives.
        transport.agents["agent-1"] = "Renamed"
        transport.pushes.emit(push("agent-1", "updated"))
        transport.listGate = null
        gate.complete(Unit)
        refresh.await()

        assertEquals("Renamed", repository.getCachedAgent(AgentId("agent-1"))?.name)
    }

    @Test
    fun withoutATransportTheRepositoryStaysOnDemandOnly() = runTest(UnconfinedTestDispatcher()) {
        val transport = PushingTransport()
        val repository = IrohAgentRepository(directoryProvider = { IrohAdminRpcAgentDirectory(transport) })
        repository.refreshAgents()
        transport.calls.clear()

        transport.pushes.emit(push("agent-1", "updated"))

        assertEquals(emptyList(), transport.calls)
    }
}
