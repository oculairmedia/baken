package com.letta.mobile.data.repository.iroh

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.process.ProcessId

import com.letta.mobile.data.chat.runtime.ChatGateway
import com.letta.mobile.data.transport.api.AppServerClientChannel
import com.letta.mobile.data.transport.appserver.DefaultAppServerClient
import com.letta.mobile.data.transport.appserver.ScriptedAppServerTransport
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.data.transport.appserver.requestId
import com.letta.mobile.data.transport.appserver.stopBackgroundProcess
import com.letta.mobile.data.transport.appserver.stopSubagentProcess
import com.letta.mobile.ui.chat.session.backgroundProcessHost
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundProcessGatewayTest {
    @Test
    fun sharedGatewaySendsOneScopedStopAndRefusalReachesComposer() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"admin_rpc_response","request_id":"${command.requestId}","success":false,"error":"host refused"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val gateway = IrohAdminRpcChatGateway(AppServerClientChannel(client, backgroundScope))
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val host = backgroundProcessHost(backgroundScope, gateway.deviceStatuses.map { it[runtime] },
            MutableStateFlow(runtime), gateway.stopBackgroundProcess)
        runCurrent()
        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"id":"p"}]}}""")
        runCurrent()
        assertEquals(listOf("p"), host.value.backgroundProcesses.map { it.id })
        host.value.stopBackgroundProcess?.invoke("p")
        val call = socket.sent.single { it["method"]?.jsonPrimitive?.content == "monitor.stop" }
        val params = call.getValue("params").jsonObject
        runCurrent()
        assertEquals("p", params["process_id"]?.jsonPrimitive?.content)
        runCurrent()
        assertEquals("agent-1", params["agent_id"]?.jsonPrimitive?.content)
        runCurrent()
        assertEquals("conv-1", params["conversation_id"]?.jsonPrimitive?.content)
        runCurrent()
        assertEquals("host refused", host.value.backgroundProcessError)
        runCurrent()
        assertTrue(host.value.backgroundProcesses.isNotEmpty())
    }

    /** A host that answers not-found has no such process to stop: no error sticks, and the row stays until its snapshot ends. */
    @Test
    fun notFoundDoesNotStickAndTheNextSnapshotClearsTheRow() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"admin_rpc_response","request_id":"${command.requestId}","success":false,"error":"Monitor not found"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val gateway = IrohAdminRpcChatGateway(AppServerClientChannel(client, backgroundScope))
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val host = backgroundProcessHost(backgroundScope, gateway.deviceStatuses.map { it[runtime] },
            MutableStateFlow(runtime), gateway.stopBackgroundProcess)
        runCurrent()
        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"process_id":"job-1","kind":"bash"}]}}""")
        runCurrent()

        host.value.stopBackgroundProcess?.invoke("job-1")
        runCurrent()
        val call = socket.sent.single { it["method"]?.jsonPrimitive?.content == "monitor.stop" }
        assertEquals("job-1", call.getValue("params").jsonObject["process_id"]?.jsonPrimitive?.content)
        runCurrent()

        assertNull(host.value.backgroundProcessError)
        assertEquals(listOf("job-1"), host.value.backgroundProcesses.map { it.id })

        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[]}}""")
        runCurrent()
        assertTrue(host.value.backgroundProcesses.isEmpty())
    }

    /**
     * A dispatched subagent's row never goes to the monitor route: the App Server owns no monitor
     * by that id, so `monitor.stop` only ever answers "Monitor not found" and stops nothing.
     */
    @Test
    fun agentTaskRowsNeverStopThroughTheMonitorRoute() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"admin_rpc_response","request_id":"${command.requestId}","success":false,"error":"Monitor not found"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val gateway = IrohAdminRpcChatGateway(AppServerClientChannel(client, backgroundScope))
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val host = backgroundProcessHost(backgroundScope, gateway.deviceStatuses.map { it[runtime] },
            MutableStateFlow(runtime), gateway.stopBackgroundProcess)
        runCurrent()
        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"process_id":"task-1","kind":"agent_task"}]}}""")
        runCurrent()

        host.value.stopBackgroundProcess?.invoke("task-1")
        runCurrent()

        assertTrue(socket.sent.none { it["method"]?.jsonPrimitive?.content == "monitor.stop" }, socket.sent.toString())
    }

    /** An agent task no registry names cannot be stopped, and the failure must say so instead of pretending it was already gone. */
    @Test
    fun unresolvedAgentTaskFailsClearly() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"admin_rpc_response","request_id":"${command.requestId}","success":false,"error":"Monitor not found"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val gateway = IrohAdminRpcChatGateway(AppServerClientChannel(client, backgroundScope))
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val host = backgroundProcessHost(backgroundScope, gateway.deviceStatuses.map { it[runtime] },
            MutableStateFlow(runtime), gateway.stopBackgroundProcess)
        runCurrent()
        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"process_id":"task-1","kind":"agent_task"}]}}""")
        runCurrent()

        host.value.stopBackgroundProcess?.invoke("task-1")
        runCurrent()

        assertTrue(host.value.backgroundProcessError != null, "an unresolvable agent task must report its failure")
        assertTrue(socket.sent.none { it["method"]?.jsonPrimitive?.content == "monitor.stop" }, socket.sent.toString())
    }

    /** A resolved agent task stops its dispatched subagent: the subagent arm names the child agent the registry resolved. */
    @Test
    fun resolvedAgentTaskStopsItsSubagent() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"admin_rpc_response","request_id":"${command.requestId}","success":true,
                "result":{"accepted":true,"stopped":true}}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val gateway = IrohAdminRpcChatGateway(AppServerClientChannel(client, backgroundScope),
            agentTaskResolver = { _, id -> if (id.value == "task-1") AgentId("agent-child-1") else null })
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val host = backgroundProcessHost(backgroundScope, gateway.deviceStatuses.map { it[runtime] },
            MutableStateFlow(runtime), gateway.stopBackgroundProcess)
        runCurrent()
        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"process_id":"task-1","kind":"agent_task"}]}}""")
        runCurrent()

        host.value.stopBackgroundProcess?.invoke("task-1")
        runCurrent()

        val call = socket.sent.single { it["method"]?.jsonPrimitive?.content == "monitor.stop" }
        val params = call.getValue("params").jsonObject
        assertEquals("agent-child-1", params["subagent_agent_id"]?.jsonPrimitive?.content)
        assertEquals("task-1", params["process_id"]?.jsonPrimitive?.content)
        assertEquals("agent-1", params["agent_id"]?.jsonPrimitive?.content)
        assertEquals("conv-1", params["conversation_id"]?.jsonPrimitive?.content)
        assertNull(host.value.backgroundProcessError)
    }

    /** The subagent arm reports the App Server's refusal (a subagent this parent does not own). */
    @Test
    fun subagentRefusalReachesTheComposer() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"admin_rpc_response","request_id":"${command.requestId}","success":false,
                "error":"Subagent agent-child-1 was not found on this computer"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val gateway = IrohAdminRpcChatGateway(AppServerClientChannel(client, backgroundScope),
            agentTaskResolver = { _, _ -> AgentId("agent-child-1") })
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val host = backgroundProcessHost(backgroundScope, gateway.deviceStatuses.map { it[runtime] },
            MutableStateFlow(runtime), gateway.stopBackgroundProcess)
        runCurrent()
        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"process_id":"task-1","kind":"agent_task"}]}}""")
        runCurrent()

        host.value.stopBackgroundProcess?.invoke("task-1")
        runCurrent()

        assertEquals("Subagent agent-child-1 was not found on this computer", host.value.backgroundProcessError)
    }

    @Test
    fun switchingHostsRetiresCallbacksEvenWhenRuntimeIdsMatch() = runTest(UnconfinedTestDispatcher()) {
        fun socket() = ScriptedAppServerTransport { command ->
            listOf("""{"type":"admin_rpc_response","request_id":"${command.requestId}","success":true,"result":{"accepted":true}}""")
        }
        fun gateway(socket: ScriptedAppServerTransport) = IrohAdminRpcChatGateway(AppServerClientChannel(
            DefaultAppServerClient(socket, parentScope = backgroundScope), backgroundScope,
        ))
        val first = socket()
        val next = socket()
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val targets = MutableStateFlow<Pair<ChatGateway, AppServerRuntimeScope>?>(gateway(first) to runtime)
        val host = backgroundProcessHost(backgroundScope, targets) { targets.value }
        val status = """{"type":"update_device_status","event_seq":1,"emitted_at":"2026-11-15T00:00:00Z","idempotency_key":"status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"id":"p"}]}}"""
        runCurrent()
        first.push(status)
        runCurrent()
        val oldStop = host.value.stopBackgroundProcess
        targets.value = gateway(next) to runtime
        oldStop?.invoke("p")
        runCurrent()
        assertTrue(host.value.backgroundProcesses.isEmpty())
        runCurrent()
        next.push(status)
        runCurrent()
        host.value.stopBackgroundProcess?.invoke("p")
        runCurrent()
        assertTrue(first.sent.none { it["method"]?.jsonPrimitive?.content == "monitor.stop" })
        runCurrent()
        assertEquals(1, next.sent.count { it["method"]?.jsonPrimitive?.content == "monitor.stop" })
    }

    /** The same binding over the native client: a not-found reply completes the stop instead of throwing. */
    @Test
    fun localNativeBindingTreatsNotFoundAsAlreadyFinished() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"monitor_stop_response","request_id":"${command.requestId}","success":false,"error":"Monitor not found"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)

        client.stopBackgroundProcess(AppServerRuntimeScope("agent-1", "conv-1"), ProcessId("task-1"))

        assertEquals("monitor_stop", socket.sent.single()["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun localNativeBindingUsesTheSameScopedProcessId() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"monitor_stop_response","request_id":"${command.requestId}","success":true}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        client.stopBackgroundProcess(AppServerRuntimeScope("agent-1", "conv-1"), ProcessId("p"))
        val call = socket.sent.single()
        assertEquals("monitor_stop", call["type"]?.jsonPrimitive?.content)
        assertEquals("p", call["process_id"]?.jsonPrimitive?.content)
        val runtime = call.getValue("runtime").jsonObject
        assertEquals("agent-1", runtime["agent_id"]?.jsonPrimitive?.content)
        assertEquals("conv-1", runtime["conversation_id"]?.jsonPrimitive?.content)
    }

    /** The same binding stops a dispatched subagent with the exact subagent_stop wire shape the App Server validates. */
    @Test
    fun localNativeBindingStopsASubagentWithSubagentStop() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"subagent_stop_response","request_id":"${command.requestId}",
                "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
                "agent_id":"agent-child-1","success":true,"stopped":true,"cleanup_confirmed":true}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)

        client.stopSubagentProcess(AppServerRuntimeScope("agent-1", "conv-1"), AgentId("agent-child-1"))

        val call = socket.sent.single()
        assertEquals("subagent_stop", call["type"]?.jsonPrimitive?.content)
        assertEquals("agent-child-1", call["agent_id"]?.jsonPrimitive?.content)
        val runtime = call.getValue("runtime").jsonObject
        assertEquals("agent-1", runtime["agent_id"]?.jsonPrimitive?.content)
        assertEquals("conv-1", runtime["conversation_id"]?.jsonPrimitive?.content)
    }

    /** A refusal (a subagent this parent does not own, or a kill failure) reaches the composer. */
    @Test
    fun localNativeBindingReportsASubagentRefusal() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"subagent_stop_response","request_id":"${command.requestId}","success":false,
                "stopped":false,"error":"Subagent agent-child-1 was not found on this computer"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)

        val failure = runCatching {
            client.stopSubagentProcess(AppServerRuntimeScope("agent-1", "conv-1"), AgentId("agent-child-1"))
        }

        assertEquals("Subagent agent-child-1 was not found on this computer", failure.exceptionOrNull()?.message)
    }

    /** Nothing left to stop (success with stopped false) completes the stop instead of throwing. */
    @Test
    fun localNativeBindingTreatsAnAlreadyFinishedSubagentAsStopped() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"subagent_stop_response","request_id":"${command.requestId}","success":true,"stopped":false}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)

        client.stopSubagentProcess(AppServerRuntimeScope("agent-1", "conv-1"), AgentId("agent-child-1"))

        assertEquals("subagent_stop", socket.sent.single()["type"]?.jsonPrimitive?.content)
    }


    private suspend fun kotlinx.coroutines.test.TestScope.nativeStatuses(
        socket: ScriptedAppServerTransport,
        client: DefaultAppServerClient,
        kind: String,
    ): Map<AppServerRuntimeScope, com.letta.mobile.data.transport.appserver.AppServerReceivedFrame> {
        val channel = AppServerClientChannel(client, backgroundScope)
        runCurrent()
        socket.push("""{"type":"toolset_status",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "device_status":{"background_processes":[{"process_id":"task-1","kind":"$kind"}]}}""")
        runCurrent()
        return channel.deviceStatuses.value
    }

    /** The native binding routes an agent-task row to subagent_stop with the PARENT runtime and the resolved child agent. */
    @Test
    fun nativeBindingRoutesAnAgentTaskRowToSubagentStop() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"subagent_stop_response","request_id":"${command.requestId}","success":true,"stopped":true}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val statuses = nativeStatuses(socket, client, "agent_task")

        client.stopBackgroundProcess(
            AppServerRuntimeScope("agent-1", "conv-1"), ProcessId("task-1"), statuses,
        ) { _, id -> AgentId("agent-child-for-${id.value}") }

        val call = socket.sent.single()
        assertEquals("subagent_stop", call["type"]?.jsonPrimitive?.content)
        assertEquals("agent-child-for-task-1", call["agent_id"]?.jsonPrimitive?.content)
        assertEquals("agent-1", call.getValue("runtime").jsonObject["agent_id"]?.jsonPrimitive?.content)
    }

    /** An agent-task row no registry names fails clearly and sends nothing, instead of a monitor_stop that answers "Monitor not found". */
    @Test
    fun nativeBindingFailsAnUnresolvableAgentTaskWithoutSendingAnything() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { emptyList() }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val statuses = nativeStatuses(socket, client, "agent_task")

        val failure = runCatching {
            client.stopBackgroundProcess(AppServerRuntimeScope("agent-1", "conv-1"), ProcessId("task-1"), statuses) { _, _ -> null }
        }

        assertTrue(failure.exceptionOrNull()?.message.orEmpty().contains("no subagent is registered"), failure.toString())
        assertTrue(socket.sent.isEmpty(), socket.sent.toString())
    }

    /** Every other kind still stops through monitor_stop. */
    @Test
    fun nativeBindingKeepsBashRowsOnMonitorStop() = runTest(UnconfinedTestDispatcher()) {
        val socket = ScriptedAppServerTransport { command ->
            listOf("""{"type":"monitor_stop_response","request_id":"${command.requestId}","success":false,"error":"Monitor not found"}""")
        }
        val client = DefaultAppServerClient(socket, parentScope = backgroundScope)
        val statuses = nativeStatuses(socket, client, "bash")

        client.stopBackgroundProcess(AppServerRuntimeScope("agent-1", "conv-1"), ProcessId("task-1"), statuses) { _, _ -> null }

        assertEquals("monitor_stop", socket.sent.single()["type"]?.jsonPrimitive?.content)
    }
}
