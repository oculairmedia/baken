package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.ActiveTurnInputController
import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.node.FakeAppServerController
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.runtime.delivery.ActiveTurnInputSubmission
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.runtime.isTurnAlreadyActiveMessage
import ca.oculair.baken.data.runtime.toAcknowledgement
import ca.oculair.baken.data.runtime.toInputAcceptance
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import ca.oculair.baken.data.transport.appserver.ScriptedAppServerTransport
import ca.oculair.baken.data.transport.appserver.requestId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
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
        val redial = serveConnection(peer, controller, host)
        redial.inbound.send(input(runtime, "req-resend", "cm-unknown", "Continue"))
        runCurrent()
        assertEquals(1, controller.steered.size)
        assertEquals(1, controller.started.size)
        controller.release.complete(Unit)
        wire.inbound.close()
        redial.inbound.close()
    }

    @Test
    fun notActiveWaitsForHeldTurnThenStartsANewTurn() = runTest {
        val controller = RecordingSteeringController(
            steeringResult = ActiveTurnInputSubmission.NotActive("engine_has_no_active_turn"),
        )
        val host = testTurnHost()
        val wire = serveConnection(peer, controller, host)
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        runCurrent()
        wire.inbound.send(input(runtime, "req-next", "cm-next", "Continue"))
        runCurrent()
        assertTrue(wire.outbound.none { it.contains("req-next") }, "must not refuse while the held turn unwinds")
        controller.release.complete(Unit)
        runCurrent()
        assertEquals(listOf("cm-owner", "cm-next"), controller.started.map { it.userMessageId() })
        assertEquals(listOf("cm-next"), controller.steered.map { it.userMessageId() })
        wire.inbound.close()
    }

    @Test
    fun twoFollowUpsStartInArrivalOrderAndRedialDoesNotStartThemAgain() = runTest {
        val controller = RecordingSteeringController(
            steeringResult = ActiveTurnInputSubmission.NotActive("engine_has_no_active_turn"),
        )
        val host = testTurnHost()
        val wire = serveConnection(peer, controller, host)
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        runCurrent()
        wire.inbound.send(input(runtime, "req-first", "cm-first", "First"))
        wire.inbound.send(input(runtime, "req-second", "cm-second", "Second"))
        runCurrent()
        assertEquals(listOf("cm-owner"), controller.started.map { it.userMessageId() })
        val redial = serveConnection(peer, controller, host)
        redial.inbound.send(input(runtime, "req-resend", "cm-first", "First"))
        runCurrent()
        controller.release.complete(Unit)
        runCurrent()
        assertEquals(listOf("cm-owner", "cm-first", "cm-second"), controller.started.map { it.userMessageId() })
        wire.inbound.close()
        redial.inbound.close()
    }

    @Test
    fun stoppedTurnDoesNotBlockReadingNextInputWhileAbortIsUnanswered() = runTest {
        val controller = RecordingSteeringController()
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        runCurrent()
        wire.inbound.send(abort(RequestId("req-abort")))
        runCurrent()
        assertTrue(controller.abortStarted.isCompleted)
        wire.inbound.send(input(runtime, "req-next", "cm-next", "Continue"))
        runCurrent()
        assertEquals(listOf("cm-next"), controller.steered.map { it.userMessageId() })
        assertTrue(wire.outbound.none { it.contains("req-abort") || it.contains("req-next") })
        controller.release.complete(Unit)
        runCurrent()
        assertEquals(listOf("cm-owner", "cm-next"), controller.started.map { it.userMessageId() })
        controller.abortReleased.complete(Unit)
        runCurrent()
        assertTrue(wire.outbound.any { it.contains("req-abort") })
        wire.inbound.close()
    }

    @Test
    fun expiredWaitReturnsRetryableBusyAndFreesMessageId() = runTest {
        val controller = RecordingSteeringController(
            steeringResult = ActiveTurnInputSubmission.NotActive("engine_has_no_active_turn"),
        )
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(input(runtime, "owner", "cm-owner", "Start"))
        runCurrent()
        wire.inbound.send(input(runtime, "busy", "cm-next", "Continue"))
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        val ack = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["request_id"] == JsonPrimitive("busy") }
        assertEquals(JsonPrimitive(false), ack["accepted"])
        assertTrue(isTurnAlreadyActiveMessage((ack["error"] as JsonPrimitive).content))
        controller.release.complete(Unit)
        runCurrent()
        wire.inbound.send(input(runtime, "retry", "cm-next", "Continue"))
        runCurrent()
        assertEquals(listOf("cm-owner", "cm-next"), controller.started.map { it.userMessageId() })
        wire.inbound.close()
    }

    @Test
    fun cancelledSteeringDoesNotBlockNextRoute() = runTest {
        val controller = RecordingSteeringController()
        controller.cancelNextSteering = true
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(input(runtime, "owner", "cm-owner", "Start"))
        runCurrent()
        wire.inbound.send(input(runtime, "cancel", "cm-cancel", "Cancel"))
        wire.inbound.send(input(runtime, "next", "cm-next", "Continue"))
        runCurrent()
        assertEquals(listOf("cm-cancel", "cm-next"), controller.steered.map { it.userMessageId() })
        controller.release.complete(Unit)
        wire.inbound.close()
    }

    @Test
    fun abortReachesUpstreamBeforeImmediatelyFollowingInput() = runTest {
        val upstream = ScriptedAppServerTransport { request ->
            if (request["type"] == JsonPrimitive("runtime_start")) {
                listOf(encodeFrame(AppServerInboundFrame.RuntimeStartResponse(request.requestId, true, runtime)))
            } else {
                emptyList()
            }
        }
        val client = DefaultAppServerClient(upstream, parentScope = backgroundScope)
        val controller = DefaultAppServerController(client, parentCoroutineContext = backgroundScope.coroutineContext)
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(abort(RequestId("req-abort")))
        wire.inbound.send(input(runtime, "req-input", "cm-input", "Continue"))
        runCurrent()
        val requests = upstream.sent.mapNotNull { it["type"] as? JsonPrimitive }
            .map { it.content }.filter { it == "abort_message" || it == "input" }
        assertEquals(listOf("abort_message", "input"), requests)
        assertTrue(wire.outbound.none { it.contains("req-abort") })
        wire.inbound.close()
    }

    @Test
    fun failingBusyReplyReleasesNextWaitingRoute() = runTest {
        val controller = staleController()
        val wire = serveConnection(peer, controller, testTurnHost())
        enqueueHeldFollowUps(wire)
        runCurrent()
        wire.beforeControlWrite = { if (it.contains("req-first")) error("scripted write failure") }
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("cm-first", "cm-second"), controller.steered.map { it.userMessageId() })
        controller.release.complete(Unit)
        runCurrent()
        assertEquals(listOf("cm-owner", "cm-second"), controller.started.map { it.userMessageId() })
        wire.inbound.close()
    }

    @Test
    fun disconnectCancelsBothPendingRoutesAndFreesTheirIds() = runTest {
        val controller = staleController()
        val host = testTurnHost()
        val wire = serveConnection(peer, controller, host)
        enqueueHeldFollowUps(wire)
        runCurrent()
        assertEquals(listOf("cm-first"), controller.steered.map { it.userMessageId() })
        assertEquals(1, wire.connection.pendingInputRouteCount)
        wire.inbound.close()
        runCurrent()
        assertEquals(0, wire.connection.pendingInputRouteCount)
        assertEquals(listOf("cm-first"), controller.steered.map { it.userMessageId() })
        controller.release.complete(Unit)
        runCurrent()
        val redial = serveConnection(peer, controller, host)
        redial.inbound.send(input(runtime, "retry-first", "cm-first", "First"))
        runCurrent()
        redial.inbound.send(input(runtime, "retry-second", "cm-second", "Second"))
        runCurrent()
        assertEquals(listOf("cm-owner", "cm-first", "cm-second"), controller.started.map { it.userMessageId() })
        redial.inbound.close()
    }

    private suspend fun kotlinx.coroutines.test.TestScope.enqueueHeldFollowUps(wire: FakeNodeWire) {
        wire.inbound.send(input(runtime, "req-owner", "cm-owner", "Start"))
        runCurrent()
        wire.inbound.send(input(runtime, "req-first", "cm-first", "First"))
        wire.inbound.send(input(runtime, "req-second", "cm-second", "Second"))
    }

    private fun staleController() = RecordingSteeringController(
        steeringResult = ActiveTurnInputSubmission.NotActive("engine_has_no_active_turn"),
    )

    private fun encodeFrame(frame: AppServerInboundFrame): String =
        AppServerProtocol.json.encodeToString(AppServerInboundFrame.serializer(), frame)

    @Test
    fun upstreamAbortAcknowledgementKeepsThePeersRequestId() = runTest {
        val upstream = ScriptedAppServerTransport()
        val client = DefaultAppServerClient(upstream, parentScope = backgroundScope)
        val controller = DefaultAppServerController(client, parentCoroutineContext = backgroundScope.coroutineContext)
        val wire = serveConnection(peer, controller, testTurnHost())
        wire.inbound.send(abort(RequestId("req-abort")))
        runCurrent()
        wire.inbound.send(abort(RequestId("req-second-abort")))
        runCurrent()
        val request = upstream.sent.single { it["type"] == JsonPrimitive("abort_message") }
        upstream.push(
            AppServerProtocol.json.encodeToString(
                AppServerInboundFrame.serializer(),
                AppServerInboundFrame.AbortMessageResponse(request.requestId, runtime, aborted = false, success = true),
            ),
        )
        runCurrent()
        val response = wire.outbound.map { AppServerProtocol.json.parseToJsonElement(it).jsonObject }
            .single { it["type"] == JsonPrimitive("abort_message_response") }
        assertEquals(JsonPrimitive("req-abort"), response["request_id"])
        val requests = upstream.sent.filter { it["type"] == JsonPrimitive("abort_message") }
        assertEquals(2, requests.size)
        upstream.push(
            AppServerProtocol.json.encodeToString(
                AppServerInboundFrame.serializer(),
                AppServerInboundFrame.AbortMessageResponse(requests.last().requestId, runtime, aborted = false, success = true),
            ),
        )
        runCurrent()
        assertTrue(wire.outbound.any { it.contains("req-second-abort") })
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

    private fun abort(requestId: RequestId): String = AppServerProtocol.json.encodeToString(
        AppServerCommand.serializer(),
        AppServerCommand.AbortMessage(runtime, requestId = requestId.value, runId = "run-owner"),
    )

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
    var cancelNextSteering = false
    val started = CopyOnWriteArrayList<TurnCommand>()
    val steered = CopyOnWriteArrayList<TurnCommand>()
    val owners = CopyOnWriteArrayList<MessageId>()
    val release = CompletableDeferred<Unit>()
    val abortStarted = CompletableDeferred<Unit>()
    val abortReleased = CompletableDeferred<Unit>()

    override suspend fun abort(runtime: AppServerRuntimeScope, runId: String?): AppServerInboundFrame.AbortMessageResponse {
        steeringResult = ActiveTurnInputSubmission.NotActive("engine_has_no_active_turn")
        abortStarted.complete(Unit)
        abortReleased.await()
        return AppServerInboundFrame.AbortMessageResponse("req-upstream", runtime, aborted = true, success = true)
    }

    override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> = flow {
        started += command
        release.await()
    }

    override suspend fun submitInputToActiveTurn(command: TurnCommand, ownerMessage: MessageId): ActiveTurnInputSubmission {
        steered += command
        owners += ownerMessage
        if (cancelNextSteering) {
            cancelNextSteering = false
            throw CancellationException("scripted steering cancellation")
        }
        return steeringResult
    }
}

private fun TurnCommand.userMessageId(): String? =
    (input as? ca.oculair.baken.runtime.TurnInput.UserMessage)?.localMessageId
