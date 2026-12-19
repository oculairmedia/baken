package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.ActiveTurnInputController
import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.node.FakeAppServerController
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.runtime.delivery.ActiveTurnInputSubmission
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.runtime.toAcknowledgement
import ca.oculair.baken.data.runtime.toInputAcceptance
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IrohNodeConnectionActiveTurnSteeringTest {
    private val peer = "a".repeat(64)
    private val runtime = AppServerRuntimeScope("agent-steer", "conv-steer")

    @Test
    fun heldAuthenticatedIngressSteersOnceWithoutStartingOrJournalingAnotherTurn() = runTest {
        val controller = RecordingSteeringController()
        val host = testTurnHost()
        val wire = serveConnection(peer, controller, host)

        wire.inbound.send(input(runtime, "req-original", "cm-original", "Start"))
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, controller.started.size)
        assertEquals(1, host.liveTurnCount)

        wire.inbound.send(input(runtime, "req-steer", "cm-steer", "Stop"))
        advanceTimeBy(100)
        runCurrent()

        assertEquals(1, controller.started.size, "steering must not invoke runTurn")
        assertEquals(listOf("cm-steer"), controller.steered.map { it.userMessageId() })
        assertEquals(listOf(MessageId("cm-original")), controller.owners, "the follow-up is bound to the matched turn's owner")
        assertEquals(1, host.liveTurnCount, "the steering admission is cleaned up after submission")
        val ack = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("req-steer") }
        assertEquals(JsonPrimitive("input_accepted"), ack["type"])
        assertEquals(JsonPrimitive(true), ack["accepted"])
        assertEquals(JsonPrimitive("queued"), ack["disposition"])
        assertEquals(JsonPrimitive(runtime.conversationId), ack.getValue("runtime").jsonObject["conversation_id"])

        wire.inbound.send(input(runtime, "req-steer-retry", "cm-steer", "Stop"))
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, controller.steered.size, "client_message_id dedup suppresses re-submission")

        controller.release.complete(Unit)
        wire.inbound.close()
    }

    @Test
    fun foreignPeerAndForeignAgentCannotAttachToHeldTurn() = runTest {
        val controller = RecordingSteeringController()
        val host = testTurnHost()
        val ownerWire = serveConnection(peer, controller, host)
        ownerWire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        advanceTimeBy(100)
        runCurrent()

        val foreignWire = serveConnection("b".repeat(64), controller, host)
        foreignWire.inbound.send(input(runtime, "req-foreign-peer", "cm-foreign-peer", "Attach"))
        ownerWire.inbound.send(
            input(runtime.copy(agentId = "agent-foreign"), "req-foreign-agent", "cm-foreign-agent", "Attach"),
        )
        advanceTimeBy(100)
        runCurrent()

        assertTrue(controller.steered.isEmpty(), "neither a foreign endpoint nor agent may steer the owner's turn")
        controller.release.complete(Unit)
        ownerWire.inbound.close()
        foreignWire.inbound.close()
    }

    @Test
    fun unknownUpstreamAcceptanceIsNotReportedAsARejection() = runTest {
        val controller = RecordingSteeringController(
            steeringResult = ActiveTurnInputSubmission.Unacknowledged("acceptance_timeout"),
        )
        val host = testTurnHost()
        val wire = serveConnection(peer, controller, host)
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        advanceTimeBy(100)
        runCurrent()

        wire.inbound.send(input(runtime, "req-unknown", "cm-unknown", "Continue"))
        advanceTimeBy(100)
        runCurrent()

        assertEquals(1, controller.steered.size)
        assertTrue(
            wire.outbound.none { it.contains("\"request_id\":\"req-unknown\"") },
            "unknown delivery must not be conflated with accepted=false",
        )
        controller.release.complete(Unit)
        wire.inbound.close()
    }

    @Test
    fun definitelyRefusedSteeringCanBeRetriedWithTheSameClientMessageId() = runTest {
        val controller = RecordingSteeringController(
            steeringResult = ActiveTurnInputSubmission.NotActive("active_turn_is_stale"),
        )
        val host = testTurnHost()
        val wire = serveConnection(peer, controller, host)
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        advanceTimeBy(100)
        runCurrent()

        wire.inbound.send(input(runtime, "req-refused", "cm-refused", "Continue"))
        advanceTimeBy(100)
        runCurrent()
        val refusal = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("req-refused") }
        assertEquals(JsonPrimitive(false), refusal["accepted"])

        controller.steeringResult = ActiveTurnInputSubmission.Accepted(InputAcceptance.Queued)
        wire.inbound.send(input(runtime, "req-retry", "cm-refused", "Continue"))
        advanceTimeBy(100)
        runCurrent()

        assertEquals(2, controller.steered.size, "a definite refusal must not suppress the retry as a duplicate")
        val retry = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("req-retry") }
        assertEquals(JsonPrimitive(true), retry["accepted"])
        controller.release.complete(Unit)
        wire.inbound.close()
    }

    @Test
    fun aSteeredInputRefusedByANamedHolderIsAcknowledgedLikeTheRelayPath() = runTest {
        val holder = "b".repeat(64)
        val refusal = """
            {"type":"input_accepted","request_id":"upstream","runtime":{"agent_id":"agent-steer","conversation_id":"conv-steer"},
             "accepted":false,"error":"not_holder: agent lives on $holder",
             "placement":{"agent_id":"agent-steer","holder_node_id":"$holder","epoch":{"n":2,"claimant":"$holder"},"state":"active"}}
        """.trimIndent()
        val ack = assertIs<AppServerInboundFrame.InputAccepted>(AppServerProtocol.decodeFrame(refusal).frame)
        val failure = assertIs<InputAcceptance.HeldElsewhere>(ack.toInputAcceptance(ack.placementRefusal))
        val controller = RecordingSteeringController(steeringResult = ActiveTurnInputSubmission.Rejected(failure))
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        advanceTimeBy(100)
        runCurrent()

        wire.inbound.send(input(runtime, "req-steer", "cm-steer", "Continue"))
        advanceTimeBy(100)
        runCurrent()

        val relayed = Json.parseToJsonElement(inputAcceptedFrame("req-steer", runtime, failure.toAcknowledgement())).jsonObject
        val steered = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("req-steer") }
        assertEquals(relayed, steered)
        assertEquals(JsonPrimitive("not_holder: agent lives on $holder"), steered["error"])
        assertTrue("placement" in steered)
        controller.release.complete(Unit)
        wire.inbound.close()
    }

    private fun input(runtime: AppServerRuntimeScope, requestId: String, messageId: String, text: String): String =
        AppServerProtocol.json.encodeToString(
            AppServerCommand.serializer(),
            AppServerCommand.Input(
                runtime = runtime,
                payload = AppServerInputPayload.CreateMessage(
                    listOf(AppServerInputMessage.userText(text = text, clientMessageId = messageId)),
                ),
                requestId = requestId,
            ),
        )
}

private class RecordingSteeringController(
    base: AppServerController = FakeAppServerController(),
    var steeringResult: ActiveTurnInputSubmission =
        ActiveTurnInputSubmission.Accepted(InputAcceptance.Queued),
) : AppServerController by base, ActiveTurnInputController {
    val started = CopyOnWriteArrayList<TurnCommand>()
    val steered = CopyOnWriteArrayList<TurnCommand>()
    val owners = CopyOnWriteArrayList<MessageId>()
    val release = CompletableDeferred<Unit>()

    override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> = flow {
        started += command
        release.await()
    }

    override suspend fun submitInputToActiveTurn(command: TurnCommand, ownerMessage: MessageId): ActiveTurnInputSubmission {
        steered += command
        owners += ownerMessage
        return steeringResult
    }
}

private fun TurnCommand.userMessageId(): String? =
    (input as? ca.oculair.baken.runtime.TurnInput.UserMessage)?.localMessageId
