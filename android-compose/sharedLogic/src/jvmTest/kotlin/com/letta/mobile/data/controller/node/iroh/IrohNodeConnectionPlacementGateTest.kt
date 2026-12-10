package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.core.ffi.CatalogDocument
import com.letta.mobile.core.ffi.CatalogEvent
import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.MembershipView
import com.letta.mobile.core.ffi.NodeEvent
import com.letta.mobile.core.ffi.NodeInfo
import com.letta.mobile.core.ffi.PeerAddress
import com.letta.mobile.core.ffi.PlacementStatus
import com.letta.mobile.data.controller.AppServerController
import com.letta.mobile.data.controller.AppServerControllerState
import com.letta.mobile.data.controller.CanonicalRuntime
import com.letta.mobile.data.controller.node.iroh.auth.IrohAuthPolicy
import com.letta.mobile.data.controller.node.link.NodeCallExchange
import com.letta.mobile.data.controller.node.link.NodeConnectionWire
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.core.CorePlacementGate
import com.letta.mobile.data.node.placement.refusals
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerInputMessage
import com.letta.mobile.data.transport.appserver.AppServerInputPayload
import com.letta.mobile.data.transport.appserver.AppServerPermissionMode
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.RuntimeEventDraft
import com.letta.mobile.runtime.TurnCommand
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * node-protocol-v1 N-4.6a: a node that runs the Rust core reads the core's gate before an `input` starts a turn.
 * Every case of `input-placement-refusal-v1.json` goes through a REAL [IrohNodeConnection] over a fake wire, the real
 * [NodeTurnHost] and the real [CorePlacementGate] over a core that answers the case's placement: an active gate or no
 * placement starts the turn; anything else starts none and answers placement-v1 P-63's refusal with the holder.
 */
class IrohNodeConnectionPlacementGateTest {
    private val fixture: JsonObject = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { it.resolve("docs/reference/contracts/node-protocol/input-placement-refusal-v1.json") }
        .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject }
    private val peerId = "d".repeat(64)
    private val requestId = fixture.getValue("request_id").jsonPrimitive.content
    private val runtime = AppServerProtocol.json.decodeFromJsonElement(
        AppServerRuntimeScope.serializer(),
        fixture.getValue("runtime"),
    )

    /** The node's wire as an in-process fake: control frames in on a channel, out into a list. */
    private class FakeWire(override val peerId: String) : NodeConnectionWire {
        override val localShell: Boolean = false
        val inbound = Channel<String>(Channel.UNLIMITED)
        val outbound = CopyOnWriteArrayList<String>()

        override suspend fun readControl(
            maxReassembledBytes: () -> Int,
            peerFrameParts: () -> Boolean,
            onFrame: suspend (String) -> Unit,
        ) {
            for (frame in inbound) onFrame(frame)
        }
        override suspend fun writeControl(frame: String) {
            outbound += frame
        }
        override suspend fun writePush(frame: String) = Unit
        override suspend fun nextCall(): NodeCallExchange? = null
        override fun onPeerCapabilities(capabilities: Set<String>) = Unit
        override fun close(code: Long, reason: String) = Unit
        override fun recordClosed() = Unit
        override fun closeAfterServe() = Unit
    }

    /** A controller whose turns hang until released, so a started turn stays live. */
    private class HangingTurnController : AppServerController {
        val commands = CopyOnWriteArrayList<TurnCommand>()
        val releaseTurns = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

        override val state: Flow<AppServerControllerState> = flowOf(AppServerControllerState.Connected)

        override suspend fun startRuntime(
            agentId: AgentId,
            conversationId: ConversationId,
            cwd: String?,
            mode: AppServerPermissionMode?,
            recoverApprovals: Boolean,
            forceDeviceStatus: Boolean,
        ): CanonicalRuntime = CanonicalRuntime(
            scope = AppServerRuntimeScope(agentId = agentId.value, conversationId = conversationId.value),
        )

        override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> {
            commands += command
            val release = CompletableDeferred<Unit>()
            releaseTurns += release
            return flow { release.await() }
        }

        override suspend fun sync(
            runtime: AppServerRuntimeScope,
            recoverApprovals: Boolean,
            forceDeviceStatus: Boolean,
            resumeInterruptedTurn: Boolean,
        ): AppServerInboundFrame.SyncResponse =
            AppServerInboundFrame.SyncResponse(requestId = "sync", runtime = runtime, success = true)

        override suspend fun abort(
            runtime: AppServerRuntimeScope,
            runId: String?,
        ): AppServerInboundFrame.AbortMessageResponse =
            AppServerInboundFrame.AbortMessageResponse(requestId = "abort", runtime = runtime, aborted = true, success = true)
    }

    /** A core that answers [answer] for every agent; only the placement read is part of the gate. */
    private class PlacementCore(var answer: () -> PlacementStatus?) : CoreNodeHandle {
        override suspend fun placement(agent: AgentId): PlacementStatus? = answer()
        override val isRunning: Boolean = true
        override suspend fun start(): String = unused()
        override suspend fun stop() = Unit
        override suspend fun address(): PeerAddress = unused()
        override suspend fun connect(peer: PeerAddress) = Unit
        override suspend fun info(): NodeInfo = unused()
        override suspend fun membership(): MembershipView = unused()
        override suspend fun catalogDocuments(): List<CatalogDocument> = emptyList()
        override suspend fun catalogViewJson(url: String): String = unused()
        override fun membershipViews(): Flow<MembershipView> = emptyFlow()
        override fun catalogEvents(): Flow<CatalogEvent> = emptyFlow()
        override fun nodeEvents(): Flow<NodeEvent> = emptyFlow()
        override fun close() = Unit

        private fun unused(): Nothing =
            throw UnsupportedOperationException("the placement gate reads placement only")
    }

    private fun inputFrame(requestId: String?, clientMessageId: String): String =
        AppServerProtocol.json.encodeToString(
            AppServerCommand.serializer(),
            AppServerCommand.Input(
                runtime = runtime,
                payload = AppServerInputPayload.CreateMessage(
                    messages = listOf(AppServerInputMessage.userText(text = "where are you", clientMessageId = clientMessageId)),
                ),
                requestId = requestId,
            ),
        )

    /** A turn host on the test's scheduler whose input passes [core]'s gate, as the node's composition builds it. */
    private fun TestScope.gatedHost(core: CoreNodeHandle?): NodeTurnHost {
        val context = backgroundScope.coroutineContext
        return NodeTurnHost(
            CoroutineScope(context + SupervisorJob(context[Job])),
            placementRefusal = CorePlacementGate { core }.refusals(),
        )
    }

    private fun TestScope.serveConnection(controller: AppServerController, host: NodeTurnHost): FakeWire {
        val wire = FakeWire(peerId)
        val connection = IrohNodeConnection(
            wire = wire,
            controller = controller,
            authentication = IrohConnectionAuthentication(
                authPolicy = IrohAuthPolicy.PeerAllowlist(setOf(peerId)),
                remoteEndpointId = peerId,
            ),
            turnHost = host,
        )
        backgroundScope.launch { connection.serve() }
        return wire
    }

    private suspend fun TestScope.send(wire: FakeWire, frame: String) {
        wire.inbound.send(frame)
        advanceTimeBy(100)
        runCurrent()
    }

    private fun refusals(wire: FakeWire): List<JsonObject> = wire.outbound
        .map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "input_accepted" && it["accepted"] == JsonPrimitive(false) }

    @Test
    fun everyGateAnswersTheInputAsTheFixtureSays() = runTest {
        for (case in fixture.getValue("cases").jsonArray.map { it.jsonObject }) {
            val name = case.getValue("name").jsonPrimitive.content
            val core = case.getValue("core")
            val controller = HangingTurnController()
            val host = gatedHost(PlacementCore { placementOf(core) })
            val wire = serveConnection(controller, host)

            send(wire, inputFrame(requestId, clientMessageId = "cm-$name"))

            val answer = case.getValue("answer")
            if (answer is JsonNull) {
                assertEquals(1, controller.commands.size, "$name: the input starts its turn")
                assertTrue(refusals(wire).isEmpty(), "$name: nothing refuses the input, saw ${wire.outbound}")
                controller.releaseTurns.single().complete(Unit)
            } else {
                val frame = refusals(wire).single()
                val echoed = AppServerProtocol.json.decodeFromJsonElement(
                    AppServerRuntimeScope.serializer(),
                    frame.getValue("runtime"),
                )
                assertEquals(runtime, echoed, "$name: the refusal names the input's runtime")
                assertEquals(JsonObject(answer.jsonObject - "runtime"), JsonObject(frame - "runtime"), "$name: the refusal")
                assertTrue(controller.commands.isEmpty(), "$name: the controller never saw the refused input")
                assertEquals(0, host.liveTurnCount, "$name: no turn started")
            }
            wire.inbound.close()
            advanceTimeBy(100)
            runCurrent()
        }
    }

    @Test
    fun aTurnAlreadyRunningIsStillServedWhileTheAgentMovesButANewInputIsHeld() = runTest {
        val here = fixture.getValue("node_id").jsonPrimitive.content
        val core = PlacementCore { status(gate = "active", state = "active", holder = here) }
        val controller = HangingTurnController()
        val host = gatedHost(core)
        val wire = serveConnection(controller, host)
        send(wire, inputFrame("req-running", clientMessageId = "cm-running"))
        assertEquals(1, controller.commands.size, "the input starts its turn while the gate is active")

        core.answer = { status(gate = "moving", state = "moving", holder = here, retryAfterMs = 2_000uL) }
        send(wire, inputFrame("req-running", clientMessageId = "cm-running"))
        send(wire, inputFrame("req-new", clientMessageId = "cm-new"))

        val acknowledgements = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "input_accepted" }
        val resent = acknowledgements.filter { it["request_id"] == JsonPrimitive("req-running") }
        assertTrue(
            resent.any { it["accepted"] == JsonPrimitive(true) },
            "the resend of the running turn is acknowledged, saw ${wire.outbound}",
        )
        val held = refusals(wire).single()
        assertEquals(JsonPrimitive("req-new"), held["request_id"], "only the new input is refused")
        val placement = held.getValue("placement").jsonObject
        assertEquals("moving", placement.getValue("state").jsonPrimitive.content)
        assertEquals(2_000L, placement.getValue("retry_after_ms").jsonPrimitive.long)
        assertEquals(1, controller.commands.size, "no second turn started")
        controller.releaseTurns.single().complete(Unit)
        wire.inbound.close()
    }

    @Test
    fun aRefusedInputWithoutRequestIdGetsNoAnswer() = runTest {
        val core = PlacementCore { status(gate = "not_holder", state = "active", holder = "b".repeat(64)) }
        val controller = HangingTurnController()
        val wire = serveConnection(controller, gatedHost(core))
        send(wire, inputFrame(null, clientMessageId = "cm-silent"))
        assertTrue(controller.commands.isEmpty(), "no turn started")
        assertTrue(wire.outbound.none { it.contains("input_accepted") }, "nothing answers, saw ${wire.outbound}")
        wire.inbound.close()
    }

    private fun placementOf(core: JsonElement): PlacementStatus? = when {
        core is JsonNull -> null
        core is JsonPrimitive -> throw CoreException.Store("the core's store failed")
        else -> core.jsonObject.let {
            PlacementStatus(
                agentId = it.getValue("agent_id").jsonPrimitive.content,
                holderNodeId = it.getValue("holder_node_id").jsonPrimitive.contentOrNull,
                epochN = it.getValue("epoch_n").jsonPrimitive.long.toULong(),
                epochClaimant = it.getValue("epoch_claimant").jsonPrimitive.content,
                state = it.getValue("state").jsonPrimitive.content,
                retryAfterMs = it.getValue("retry_after_ms").jsonPrimitive.longOrNull?.toULong(),
                gate = it.getValue("gate").jsonPrimitive.content,
                tipSeq = it.getValue("tip_seq").jsonPrimitive.long.toULong(),
            )
        }
    }

    private fun status(gate: String, state: String, holder: String, retryAfterMs: ULong? = null) = PlacementStatus(
        agentId = runtime.agentId,
        holderNodeId = holder,
        epochN = 1uL,
        epochClaimant = holder,
        state = state,
        retryAfterMs = retryAfterMs,
        gate = gate,
        tipSeq = 1uL,
    )
}
