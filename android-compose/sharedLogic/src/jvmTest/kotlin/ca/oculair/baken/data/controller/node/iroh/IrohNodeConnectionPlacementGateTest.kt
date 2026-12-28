package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.FailoverSetting
import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.core.ffi.MoveCheck
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.TakeoverOutcome
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeAgentControl
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.CorePlacementGate
import ca.oculair.baken.data.node.placement.refusals
import ca.oculair.baken.data.runtime.delivery.ForeignHolder
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.runtime.toAcknowledgement
import ca.oculair.baken.data.runtime.toInputAcceptance
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
import kotlin.test.assertIs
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
    private val cases: Map<String, JsonObject> = fixture.getValue("cases").jsonArray
        .map { it.jsonObject }
        .associateBy { it.getValue("name").jsonPrimitive.content }

    /** A core that answers [answer] for every agent; only the placement read is part of the gate. */
    private class PlacementCore(var answer: () -> PlacementStatus?) : CoreNodeAgentControl {
        override suspend fun placement(agent: AgentId): PlacementStatus? = answer()
        override suspend fun createAgent(agent: AgentId): Unit = unused()
        override suspend fun moveAgent(agent: AgentId, target: CoreNodeId): ULong = unused()
        override suspend fun takeOverAgent(agent: AgentId): TakeoverOutcome = unused()

        override suspend fun moveCheck(agent: AgentId, targets: List<CoreNodeId>): List<MoveCheck> = unused()
        override suspend fun failoverSetting(agent: AgentId): FailoverSetting? = unused()
        override suspend fun localPlacements(): List<LocalPlacement> = unused()
        override fun localPlacementViews(): Flow<List<LocalPlacement>> = unused()

        private fun unused(): Nothing =
            throw UnsupportedOperationException("the placement gate reads placement only")
    }

    /** An `input` for the fixture's runtime; the same [requestId] is the same message, resent. */
    private fun inputFrame(requestId: String?): String =
        AppServerProtocol.json.encodeToString(
            AppServerCommand.serializer(),
            AppServerCommand.Input(
                runtime = runtime,
                payload = AppServerInputPayload.CreateMessage(
                    messages = listOf(
                        AppServerInputMessage.userText(text = "where are you", clientMessageId = "cm-${requestId ?: "none"}"),
                    ),
                ),
                requestId = requestId,
            ),
        )

    /** A turn host on the test's scheduler whose input passes [core]'s gate, as the node's composition builds it. */
    private fun TestScope.gatedHost(core: CoreNodeAgentControl?): NodeTurnHost =
        testTurnHost(placementRefusal = CorePlacementGate { core }.refusals())

    private suspend fun TestScope.send(wire: FakeNodeWire, frame: String) {
        wire.inbound.send(frame)
        advanceTimeBy(100)
        runCurrent()
    }

    private fun refusals(wire: FakeNodeWire): List<JsonObject> = wire.outbound
        .map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "input_accepted" && it["accepted"] == JsonPrimitive(false) }

    @Test
    fun aRelayPreservesThePlacementContractUnderItsOwnRequestId() {
        for ((name, case) in cases) {
            val answer = case.getValue("answer") as? JsonObject ?: continue
            val received = AppServerProtocol.decodeFrame(answer.toString())
            val ack = assertIs<AppServerInboundFrame.InputAccepted>(received.frame)
            val relayed = inputAcceptedFrame("relay-id", runtime, ack.toInputAcceptance(ack.placementRefusal).toAcknowledgement())
            val expected = JsonObject(answer + ("request_id" to JsonPrimitive("relay-id")))
            assertEquals(expected, Json.parseToJsonElement(relayed).jsonObject, name)
        }
    }

    /** The client side of the same fixture: only a stable holder on another core is typed as held elsewhere. */
    @Test
    fun onlyTheHeldElsewhereCaseNamesAHolderToTheClient() {
        for ((name, case) in cases) {
            val answer = case.getValue("answer") as? JsonObject ?: continue
            val ack = assertIs<AppServerInboundFrame.InputAccepted>(AppServerProtocol.decodeFrame(answer.toString()).frame)
            val acceptance = ack.toInputAcceptance(ack.placementRefusal)
            if (name == "held_elsewhere") {
                val held = assertIs<InputAcceptance.HeldElsewhere>(acceptance, name)
                assertEquals(ForeignHolder("b".repeat(64), epoch = 2, claimant = "b".repeat(64)), held.holder)
            } else {
                assertTrue(acceptance !is InputAcceptance.HeldElsewhere, name)
            }
        }
    }

    @Test
    fun everyGateAnswersTheInputAsTheFixtureSays() = runTest {
        for ((name, case) in cases) {
            val controller = HangingTurnController()
            val host = gatedHost(PlacementCore { placementOf(name) })
            val wire = serveConnection(peerId, controller, host)

            send(wire, inputFrame(requestId))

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
    fun aKnownLogWithoutAValidWriterRefusesInputBeforeStartingATurn() = runTest {
        val core = PlacementCore { throw CoreException.Log("no valid placement for stored log") }
        val controller = HangingTurnController()
        val host = gatedHost(core)
        val wire = serveConnection(peerId, controller, host)

        send(wire, inputFrame(requestId))

        val refusal = refusals(wire).single()
        assertEquals(JsonPrimitive(requestId), refusal["request_id"])
        assertEquals(JsonPrimitive("placement_unavailable"), refusal["error"])
        assertEquals(2_000L, refusal.getValue("retry_after_ms").jsonPrimitive.long)
        assertTrue("placement" !in refusal)
        assertTrue(controller.commands.isEmpty())
        assertEquals(0, host.liveTurnCount)
        wire.inbound.close()
    }

    @Test
    fun aTurnAlreadyRunningIsStillServedWhileTheAgentMovesButANewInputIsHeld() = runTest {
        val core = PlacementCore { placementOf("active_here") }
        val controller = HangingTurnController()
        val host = gatedHost(core)
        val wire = serveConnection(peerId, controller, host)
        send(wire, inputFrame("req-running"))
        assertEquals(1, controller.commands.size, "the input starts its turn while the gate is active")

        core.answer = { placementOf("moving_here") }
        send(wire, inputFrame("req-running"))
        send(wire, inputFrame("req-new"))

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
    fun repeatedRefusalDoesNotConsumeTheInputId() = runTest {
        val core = PlacementCore { placementOf("moving_here") }
        val controller = HangingTurnController()
        val host = gatedHost(core)
        val wire = serveConnection(peerId, controller, host)
        val frame = inputFrame(requestId)
        repeat(2) { send(wire, frame) }
        assertEquals(2, refusals(wire).size)
        assertTrue(wire.outbound.none { it.contains("input_accepted") && it.contains("\"accepted\":true") })
        assertTrue(controller.commands.isEmpty())

        core.answer = { placementOf("active_here") }
        send(wire, frame)
        send(wire, frame)
        assertEquals(1, controller.commands.size)
        controller.releaseTurns.single().complete(Unit)
        wire.inbound.close()
    }

    @Test
    fun cancellingTheConnectionBeforeItsInputJobRunsLeavesTheIdRetryable() = runTest {
        val controller = HangingTurnController()
        val host = gatedHost(PlacementCore { placementOf("active_here") })
        val first = serveConnection(peerId, controller, host)
        first.afterControlFrame = {
            assertEquals(1, host.liveTurnCount, "the input was reserved before cancellation")
            kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
        }
        val frame = inputFrame(requestId)
        send(first, frame)
        assertTrue(controller.commands.isEmpty())
        assertEquals(0, host.liveTurnCount)

        val retry = serveConnection(peerId, controller, host)
        send(retry, frame)
        send(retry, frame)
        assertEquals(1, controller.commands.size)
        controller.releaseTurns.single().complete(Unit)
        retry.inbound.close()
    }

    @Test
    fun aRefusedInputWithoutRequestIdGetsNoAnswer() = runTest {
        val core = PlacementCore { placementOf("held_elsewhere") }
        val controller = HangingTurnController()
        val wire = serveConnection(peerId, controller, gatedHost(core))
        send(wire, inputFrame(null))
        assertTrue(controller.commands.isEmpty(), "no turn started")
        assertTrue(wire.outbound.none { it.contains("input_accepted") }, "nothing answers, saw ${wire.outbound}")
        wire.inbound.close()
    }

    /** The fixture case [name]'s core answer as the ffi returns it: a status, none, or a failed call. */
    private fun placementOf(name: String): PlacementStatus? {
        val core = cases.getValue(name).getValue("core")
        return when {
            core is JsonNull -> null
            core is JsonPrimitive -> throw CoreException.Store("the core's store failed")
            else -> core.jsonObject.toPlacementStatus()
        }
    }

    private fun JsonObject.toPlacementStatus() = PlacementStatus(
        agentId = getValue("agent_id").jsonPrimitive.content,
        holderNodeId = getValue("holder_node_id").jsonPrimitive.contentOrNull,
        epochN = getValue("epoch_n").jsonPrimitive.long.toULong(),
        epochClaimant = getValue("epoch_claimant").jsonPrimitive.content,
        state = getValue("state").jsonPrimitive.content,
        retryAfterMs = getValue("retry_after_ms").jsonPrimitive.longOrNull?.toULong(),
        gate = getValue("gate").jsonPrimitive.content,
        tipSeq = getValue("tip_seq").jsonPrimitive.long.toULong(),
    )
}
