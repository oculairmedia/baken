package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ingress.InputAdmission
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
import ca.oculair.baken.data.chat.send.isOtherClientBusyRejection
import ca.oculair.baken.data.transport.BridgeTurnStatus
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertFalse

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
        runCurrent()

        wire.inbound.send(input(runtime, "req-unknown", "cm-unknown", "Continue"))
        runCurrent()

        assertEquals(1, controller.steered.size)
        assertTrue(
            wire.outbound.none { it.contains("\"request_id\":\"req-unknown\"") },
            "unknown delivery must not be conflated with accepted=false",
        )
        wire.inbound.send(input(runtime, "req-unknown-retry", "cm-unknown", "Continue"))
        runCurrent()
        assertEquals(1, controller.steered.size)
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
        runCurrent()
        val baseline = host.liveTurnCount
        assertEquals(1, baseline)
        val releaseRefusal = CompletableDeferred<Unit>()
        wire.afterControlWrite = { frame ->
            if (frame.contains("\"request_id\":\"req-refused\"")) releaseRefusal.await()
        }
        wire.inbound.send(input(runtime, "req-refused", "cm-refused", "Continue"))
        runCurrent()
        val refusal = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("req-refused") }
        assertEquals(JsonPrimitive(false), refusal["accepted"])

        controller.steeringResult = ActiveTurnInputSubmission.Accepted(InputAcceptance.Queued)
        val releaseRetry = CompletableDeferred<Unit>()
        controller.beforeSteeringResult = { releaseRetry.await() }
        wire.inbound.send(input(runtime, "req-retry", "cm-refused", "Continue"))
        runCurrent()
        assertEquals(2, controller.steered.size, "retry must steer while the refusal write is suspended")
        assertEquals(baseline + 2, host.liveTurnCount)

        releaseRefusal.complete(Unit)
        runCurrent()
        assertEquals(baseline + 1, host.liveTurnCount)
        val key = Triple(runtime.agentId, runtime.conversationId, "cm-refused")
        assertEquals(2, host.admitInput(InputAdmission(key)) { false }, "old completion must preserve the retry's reservation")
        wire.inbound.send(input(runtime, "req-third", "cm-refused", "Continue"))
        runCurrent()
        assertEquals(2, controller.steered.size)

        releaseRetry.complete(Unit)
        runCurrent()
        assertEquals(baseline, host.liveTurnCount)
        val retry = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("req-retry") }
        assertEquals(JsonPrimitive(true), retry["accepted"])
        controller.release.complete(Unit)
        wire.inbound.close()
    }

    /** The installed app holds and resends a message only when the refusal reads as busy. */
    @Test
    fun aFollowUpThatFindsTheHeldTurnEndingIsRefusedAsBusySoTheAppRetries() = runTest {
        listOf("engine_has_no_active_turn", "active_turn_is_stale").forEach { reason ->
            assertTrue(appRetries(refusalFor(reason)), reason)
        }
        assertFalse(appRetries(refusalFor("only_user_messages_can_follow_an_active_turn")), "a permanent refusal must not be retried")
    }

    private suspend fun TestScope.refusalFor(reason: String): String {
        val controller = RecordingSteeringController(steeringResult = ActiveTurnInputSubmission.NotActive(reason))
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        runCurrent()
        wire.inbound.send(input(runtime, "req-next", "cm-next", "Continue"))
        runCurrent()
        val ack = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("req-next") }
        assertEquals(JsonPrimitive(false), ack["accepted"])
        controller.release.complete(Unit)
        wire.inbound.close()
        return ack.getValue("error").jsonPrimitive.content
    }

    private fun appRetries(error: String): Boolean = isOtherClientBusyRejection(
        BridgeTurnStatus.Failed, InputAcceptance.NotEnqueued(error).failureReason,
        bufferedErrorKind = null, deliveredAssistantContent = false,
    )

    @Test
    fun aStopIsAnsweredWithTheRequestIdTheAppSent() = runTest {
        val controller = object : AppServerController by FakeAppServerController() {
            override suspend fun abort(runtime: AppServerRuntimeScope, runId: String?) =
                AppServerInboundFrame.AbortMessageResponse(requestId = "host-request", runtime = runtime, success = true, aborted = true)
        }
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(
            AppServerProtocol.json.encodeToString(
                AppServerCommand.serializer(), AppServerCommand.AbortMessage(runtime, requestId = "req-stop", runId = "local-run-1"),
            ),
        )
        runCurrent()
        val answer = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["type"] == JsonPrimitive("abort_message_response") }
        assertEquals(JsonPrimitive("req-stop"), answer["request_id"])
        assertEquals(JsonPrimitive(true), answer["aborted"])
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
    var beforeSteeringResult: suspend () -> Unit = {}
    val owners = CopyOnWriteArrayList<MessageId>()
    val release = CompletableDeferred<Unit>()

    override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> = flow {
        started += command
        release.await()
    }

    override suspend fun submitInputToActiveTurn(command: TurnCommand, ownerMessage: MessageId): ActiveTurnInputSubmission {
        steered += command
        owners += ownerMessage
        beforeSteeringResult()
        return steeringResult
    }
}

private fun TurnCommand.userMessageId(): String? =
    (input as? ca.oculair.baken.runtime.TurnInput.UserMessage)?.localMessageId
