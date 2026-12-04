package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `monitor.stop` route's subagent arm: a dispatched subagent's row — the client resolved the
 * row's process id to its child agent from its subagent registry — must forward the App Server's
 * `subagent_stop` command in the exact wire shape the pinned 0.34.70 App Server validates
 * (`request_id`, the PARENT `runtime`, the child `agent_id`), and must read the reply's
 * `success`/`stopped` pair. It must never fall back to the monitor arm: the App Server owns no
 * monitor by that row's process id, so `monitor_stop` could only answer "Monitor not found".
 */
class SubagentStopContractTest {
    private class Client : AppServerClient {
        val calls = mutableListOf<AppServerCommand.SubagentStop>()
        var success = true
        var stopped = true
        var error: String? = null
        override val events: Flow<AppServerReceivedFrame> = emptyFlow()
        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unused")
        override suspend fun input(command: AppServerCommand.Input) = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = error("unused")
        override suspend fun monitorStop(command: AppServerCommand.MonitorStop): AppServerInboundFrame.MonitorStopResponse =
            error("a resolved subagent row must not reach the monitor arm")

        override suspend fun subagentStop(command: AppServerCommand.SubagentStop): AppServerInboundFrame.SubagentStopResponse {
            calls += command
            return AppServerInboundFrame.SubagentStopResponse(
                requestId = command.requestId,
                runtime = command.runtime,
                agentId = command.agentId,
                success = success,
                stopped = stopped,
                error = error,
            )
        }
    }

    /** The fixture's cases by name, so this test and MonitorStopContractTest share one contract. */
    private val cases: Map<String, JsonObject> = LettaJson.wire.parseToJsonElement(
        File("src/commonTest/resources/contracts/monitor.stop/process-v1.json").readText(),
    ).jsonObject.getValue("cases").jsonArray
        .map { it.jsonObject }
        .associateBy { it.getValue("name").jsonPrimitive.content }

    private val params = cases.getValue("subagent_accepted").getValue("params").jsonObject

    private suspend fun call(
        client: AppServerClient?,
        caseParams: JsonObject = params,
        context: AdminRpcRequestContext = AdminRpcRequestContext.Authenticated,
    ): String = AdminRpcRegistry.buildRouter(native = AdminRpcNativeSources(nativeClient = client)).dispatch(
        // "contract" is the request id the fixture's expected_response envelope carries.
        AdminRpcInvocation("contract", "monitor.stop", caseParams, context),
    )

    @Test
    fun fixtureForwardsExactlyTheSubagentStopWireShape() = runTest {
        val client = Client()
        val result = LettaJson.wire.parseToJsonElement(call(client)).jsonObject
        assertEquals(cases.getValue("subagent_accepted").getValue("expected_response").jsonObject, result)
        val command = client.calls.single()
        assertEquals(AppServerRuntimeScope("agent-1", "conv-1"), command.runtime)
        assertEquals(AgentId("agent-child-1"), command.agentId)
        assertTrue(command.requestId.isNotBlank())
        val wire = LettaJson.wire.parseToJsonElement(AppServerProtocol.encodeCommand(command)).jsonObject
        assertEquals("subagent_stop", wire.getValue("type").jsonPrimitive.content)
        assertEquals(setOf("type", "request_id", "runtime", "agent_id"), wire.keys)
        assertEquals("agent-1", wire.getValue("runtime").jsonObject.getValue("agent_id").jsonPrimitive.content)
        assertEquals("conv-1", wire.getValue("runtime").jsonObject.getValue("conversation_id").jsonPrimitive.content)
        assertEquals("agent-child-1", wire.getValue("agent_id").jsonPrimitive.content)
    }

    @Test
    fun alreadyFinishedStopsNothingAndIsStillAccepted() = runTest {
        val client = Client().apply { stopped = false }
        val case = cases.getValue("subagent_already_finished")
        val result = LettaJson.wire.parseToJsonElement(call(client, case.getValue("params").jsonObject)).jsonObject
        assertEquals(case.getValue("expected_response").jsonObject, result)
    }

    @Test
    fun failureIsAnError() = runTest {
        val client = Client().apply {
            success = false
            stopped = false
            error = "Subagent agent-child-1 was not found on this computer"
        }
        val result = call(client)
        assertTrue(result.contains("\"success\":false") && result.contains(client.error.orEmpty()), result)
    }

    @Test
    fun missingNativeClientFailsClearly() = runTest {
        assertTrue(call(null).contains("capability_unavailable"))
    }

    @Test
    fun blankSubagentAgentIdIsAnError() = runTest {
        val blank = JsonObject(params + ("subagent_agent_id" to kotlinx.serialization.json.JsonPrimitive("")))
        assertTrue(call(Client(), blank).contains("\"success\":false"))
    }

    @Test
    fun missingParamsAndDeniedConversationNeverDispatch() = runTest {
        val client = Client()
        assertTrue(call(client, JsonObject(params - "process_id")).contains("\"success\":false"))
        assertTrue(call(client, JsonObject(params - "agent_id")).contains("\"success\":false"))
        assertTrue(call(client, context = AdminRpcRequestContext(true, setOf("elsewhere"))).contains("\"success\":false"))
        assertTrue(client.calls.isEmpty())
    }
}
