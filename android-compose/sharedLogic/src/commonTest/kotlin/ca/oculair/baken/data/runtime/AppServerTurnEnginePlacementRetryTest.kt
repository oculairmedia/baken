package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine.Event

import ca.oculair.baken.data.turn.TurnLeasePhase
import ca.oculair.baken.data.turn.TurnReleaseReason

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.runtime.delivery.ForeignHolder
import ca.oculair.baken.data.runtime.delivery.INPUT_DELIVERY_GATE_MS
import ca.oculair.baken.data.runtime.delivery.INPUT_NOT_ENQUEUED_MARKER
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.ToolApprovalDecision
import ca.oculair.baken.runtime.ToolApprovalDecisionValue
import ca.oculair.baken.runtime.ToolApprovalId
import ca.oculair.baken.runtime.ToolApprovalScope
import ca.oculair.baken.runtime.ToolCallId
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The original acknowledged send owns the only possible placement retry and the relay's one final answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEnginePlacementRetryTest {
    private val scope = AppServerRuntimeScope("agent-1", "conv-1")
    private val command = TurnCommand(
        backendId = BackendId("app-server"),
        runtimeId = RuntimeId("test-runtime"),
        agentId = AgentId(scope.agentId),
        conversationId = ConversationId(scope.conversationId),
        input = TurnInput.UserMessage(localMessageId = "local-1", text = "the original message"),
    )

    @Test
    fun movingHoldsThePromptAndUsesANewRequestIdForTheSameInputExactlyOnce() = runTest {
        val client = RefusingHost { attempt -> if (attempt == 1) moving else ACCEPTED_FIELDS }
        val turn = start(client)
        advanceTimeBy(RETRY_MS - 1)
        runCurrent()
        assertEquals(1, client.inputs.size)
        assertTrue(client.acks.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, client.inputs.size)
        val (first, second) = client.inputs
        assertNotEquals(first.requestId, second.requestId)
        assertEquals(first.copy(requestId = second.requestId), second)
        assertEquals("local-1", assertIs<AppServerInputPayload.CreateMessage>(second.payload).messages.single().clientMessageId)
        assertEquals(listOf(TurnInputAcknowledgement.Started), client.acks)
        client.emit(TurnEngineTestFrames(scope).streamDelta("stop_reason"))
        turn.join()
        assertEquals(RuntimeRunStatus.Completed, client.drafts.last().runLifecycleStatus())
        assertEquals(2, client.inputs.size)
    }

    @Test
    fun relayTerminalsCannotConsumeTheRetryAndItsOwnLostAckStillTimesOut() = runTest {
        val refused = CompletableDeferred<String>()
        val client = RefusingHost { attempt -> if (attempt == 1) refused.await() else awaitCancellation() }
        val turn = start(client)
        val frames = TurnEngineTestFrames(scope)
        val other = TestRun("run-ahead")
        // One terminal is already waiting for the first ack. The relay's idle and finish follow the refusal.
        client.emit(frames.streamDelta("stop_reason", other))
        runCurrent()
        refused.complete(moving)
        runCurrent()
        client.emit(frames.loopStatus(TestLoopState.WaitingOnInput))
        client.emit(frames.turnFinished(other, turn = 1))
        advanceTimeBy(RETRY_MS - 1)
        runCurrent()
        assertTrue(turn.isActive)
        assertTrue(client.acks.isEmpty())
        assertEquals(1, client.inputs.size)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, client.inputs.size)
        val own = TestRun("run-own")
        client.emit(frames.streamDelta("assistant_message", own))
        client.emit(frames.turnFinished(own, turn = 2))
        advanceTimeBy(InputAcknowledgementLatch.PRE_ACK_TERMINAL_WAIT_MS - 1)
        runCurrent()
        assertTrue(turn.isActive, "the second send has a fresh acknowledgement latch")
        advanceTimeBy(2)
        runCurrent()
        assertTrue(turn.isCompleted)
        assertEquals(RuntimeRunStatus.Completed, client.drafts.last().runLifecycleStatus())
        assertEquals(2, client.inputs.size)
    }

    @Test
    fun aRunBoundToThisPromptEndsTheTurnDuringBackoffWithoutResending() = runTest {
        val client = RefusingHost { moving }
        val turn = start(client)
        val own = TestRun("run-own")
        val active = TestLoopState.ProcessingApiResponse.frame(listOf(own))
        val mapping = mapOf("run-own" to listOf("local-1"))
        client.emit(active.copy(loopStatus = active.loopStatus.copy(clientMessageIdsByRunId = mapping)))
        client.emit(own.turnFinished(turn = 1))
        advanceTimeBy(RETRY_MS + 1)
        runCurrent()
        assertTrue(turn.isCompleted)
        assertEquals(RuntimeRunStatus.Completed, client.drafts.last().runLifecycleStatus())
        assertEquals(1, client.inputs.size)
    }

    @Test
    fun temporaryRefusalsEachStopAtTwoSendsAndRelayOnlyTheFinalRefusal() = runTest {
        for (refusal in listOf(UNAVAILABLE_FIELDS, moving)) {
            val client = RefusingHost { refusal }
            val startedAt = testScheduler.currentTime
            start(client).join()
            assertEquals(RETRY_MS, testScheduler.currentTime - startedAt)
            assertEquals(2, client.inputs.size)
            val expected = AppServerProtocol.json.parseToJsonElement("{$refusal}").jsonObject
            val ack = client.acks.single()
            assertEquals(JsonObject(expected.filterKeys { it != "accepted" && it != "error" }), ack.placementFields)
            assertEquals(RuntimeRunStatus.Failed, client.drafts.last().runLifecycleStatus())
        }
    }

    @Test
    fun onlyACompleteMovingPlacementOrUnavailabilityWithTheContractDelayCanRetry() = runTest {
        val invalid = listOf(
            moving.replace("moving", "unknown"),
            moving.replace("moving", "active"),
            moving.replace("agent-1", "agent-2"),
            moving.replace(holder, "short"),
            moving.replaceFirst(holder, "b".repeat(64)),
            moving.replace("\"n\":1", "\"n\":0"),
            moving.replace("\"claimant\"", "\"other\""),
            moving.replace("2000", "\"2000\""),
            moving.replace("2000", "-1"),
            moving.replace("2000", "60000"),
            moving.replace(",\"retry_after_ms\":2000", ""),
            moving.substringBefore(",\"placement\""),
            "$moving,\"retry_after_ms\":2000",
            "$UNAVAILABLE_FIELDS,\"placement\":null",
            UNAVAILABLE_FIELDS.substringBefore(",\"retry_after_ms\""),
            UNAVAILABLE_FIELDS.replace("2000", "1.5"),
        )
        for (refusal in invalid) {
            val client = RefusingHost { refusal }
            start(client).join()
            assertEquals(1, client.inputs.size, refusal)
            assertNull(client.acks.single().placementFields)
        }
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun aStableForeignHolderIsReportedWithoutDiallingOrResending() = runTest {
        val client = RefusingHost { foreignActive }
        start(client).join()
        assertEquals(1, client.inputs.size)
        assertEquals(0, client.plainInputs)
        assertEquals(0L, testScheduler.currentTime)
        val ack = client.acks.single()
        assertTrue("placement" in requireNotNull(ack.placementFields))
        assertEquals(ForeignHolder(other, epoch = 2, claimant = other), ack.heldElsewhere)
        val failed = assertIs<RuntimeEventPayload.RunLifecycleChanged>(client.drafts.last().payload)
        assertEquals(RuntimeRunStatus.Failed, failed.status)
        assertEquals("${INPUT_NOT_ENQUEUED_MARKER}not_holder: agent lives on $other", failed.reason)
    }

    @Test
    fun aHeldElsewhereRefusalIsTypedWithTheHolderAndEpochButRoutesNowhere() = runTest {
        val client = RefusingHost { foreignActive }
        val acceptance = client.sendInputAwaitingAcceptance(promptInput(), "request-x")
        val held = assertIs<InputAcceptance.HeldElsewhere>(acceptance)
        assertEquals(ForeignHolder(other, epoch = 2, claimant = other), held.holder)
        assertEquals("held_elsewhere", held.kind)
        assertEquals(TurnReleaseReason.INPUT_REJECTED, held.releaseReason)
        assertEquals(1, client.inputs.size)
    }

    @Test
    fun onlyAStableActiveHolderIsHeldElsewhere() = runTest {
        val notHeldElsewhere = listOf(
            moving,
            UNAVAILABLE_FIELDS,
            placeless,
            placeless.replace("placeless", "superseded_unknown"),
            foreignActive.replace("\"n\":2", "\"n\":0"),
            foreignActive.replace("agent-1", "agent-2"),
            foreignActive.replaceFirst(other, "c".repeat(64)),
            "$foreignActive,\"retry_after_ms\":2000",
        )
        for (refusal in notHeldElsewhere) {
            val acceptance = RefusingHost { refusal }.sendInputAwaitingAcceptance(promptInput(), "request-x")
            assertTrue(acceptance !is InputAcceptance.HeldElsewhere, refusal)
        }
    }

    @Test
    fun aHeldElsewhereAckForAnotherRequestOrScopeIsNotTyped() = runTest {
        val hosts = listOf(
            RefusingHost { foreignActive }.apply { ackRequest = "previous-request" },
            RefusingHost { foreignActive }.apply { ackConversation = "another-chat" },
        )
        for (host in hosts) {
            val acceptance = host.sendInputAwaitingAcceptance(promptInput(), "request-x")
            assertIs<InputAcceptance.Rejected>(acceptance)
            assertNull(acceptance.placement)
        }
    }

    @Test
    fun anApprovalRefusedByAForeignHolderStaysAPlainRejection() = runTest {
        val decision = ToolApprovalDecision(
            ToolApprovalId("approval-1"), ToolCallId("call-1"), ToolApprovalDecisionValue.Denied, ToolApprovalScope.Once,
        )
        val client = RefusingHost { foreignActive }
        start(client, command.copy(input = TurnInput.ToolApprovalResponse(decision))).join()
        assertEquals(1, client.inputs.size)
        assertNull(client.acks.single().heldElsewhere)
    }

    private fun promptInput(): AppServerCommand.Input = command.toInputCommand(scope, externalToolRegistry = null)

    @Test
    fun mismatchedScopeOrRequestAndAReusedRequestIdDoNotReplay() = runTest {
        val hosts = listOf(
            RefusingHost { moving }.apply { ackAgent = "someone-else" },
            RefusingHost { UNAVAILABLE_FIELDS }.apply { ackConversation = "another-chat" },
            RefusingHost { UNAVAILABLE_FIELDS }.apply { ackRequest = "previous-request" },
            RefusingHost { UNAVAILABLE_FIELDS }.apply { reuseRequestId = true },
        )
        for (host in hosts) {
            start(host).join()
            assertEquals(1, host.inputs.size)
            assertEquals(RuntimeRunStatus.Failed, host.drafts.last().runLifecycleStatus())
        }
    }

    @Test
    fun cancellingDuringTheDelayPreventsAnotherSend() = runTest {
        val client = RefusingHost { moving }
        val turn = start(client)
        turn.cancelAndJoin()
        advanceTimeBy(RETRY_MS + 1)
        runCurrent()
        assertEquals(1, client.inputs.size)
        assertTrue(client.acks.isEmpty())
    }

    @Test
    fun aSupersededConnectionOrAChangedLeaseCannotSendTheHeldPrompt() = runTest {
        val invalidations = listOf<RefusingHost.() -> Unit>(
            { generation += 1 },
            {
                generation++
                slot.apply(Event.Carried(slot.state.token, generation))
            },
            { slot.apply(Event.Retire(slot.state.token, slot.state.phase)) },
            { slot.apply(Event.Promoted(slot.state.token, "already-started")) },
            { slot.boundaryGate.beginAbort(checkNotNull(slot.lease).token) },
            { emit(TurnEngineTestFrames(scope).streamDelta("assistant_message")) },
            { slot.runtimeScope = null },
        )
        for (invalidate in invalidations) {
            val client = RefusingHost { UNAVAILABLE_FIELDS }
            val turn = start(client)
            client.invalidate()
            turn.join()
            assertEquals(1, client.inputs.size)
        }
    }

    @Test
    fun anIntermediateRelayForwardsTheHintWithoutSpendingAnotherRetryBudget() = runTest {
        val client = RefusingHost { moving }.apply { relaying = true }
        start(client).join()
        assertEquals(1, client.inputs.size)
        assertTrue("placement" in requireNotNull(client.acks.single().placementFields))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun theSecondAttemptNeverFallsBackToAnUnacknowledgedThirdSend() = runTest {
        val client = RefusingHost { attempt ->
            if (attempt == 1) moving else throw UnsupportedOperationException("ack support lost")
        }
        start(client).join()
        assertEquals(2, client.inputs.size)
        assertEquals(0, client.plainInputs)
    }

    @Test
    fun aMissingSecondAcknowledgementClosesAtTheGateEvenWithoutAnAdvertisedVersion() = runTest {
        val client = RefusingHost { attempt ->
            if (attempt == 1) moving else awaitCancellation()
        }
        start(client).join()
        assertEquals(RETRY_MS + INPUT_DELIVERY_GATE_MS, testScheduler.currentTime)
        assertEquals(2, client.inputs.size)
        assertEquals(RuntimeRunStatus.Failed, client.drafts.last().runLifecycleStatus())
    }

    @Test
    fun anApprovalIsNeverReplayedForPlacement() = runTest {
        val decision = ToolApprovalDecision(
            ToolApprovalId("approval-1"), ToolCallId("call-1"), ToolApprovalDecisionValue.Denied, ToolApprovalScope.Once,
        )
        val client = RefusingHost { UNAVAILABLE_FIELDS }
        start(client, command.copy(input = TurnInput.ToolApprovalResponse(decision))).join()
        assertIs<AppServerInputPayload.ApprovalResponse>(client.inputs.single().payload)
        assertNull(client.acks.single().placementFields)
        assertEquals(0L, testScheduler.currentTime)
    }

    private fun TestScope.start(host: RefusingHost, prompt: TurnCommand = command) =
        launch(TurnInputAcknowledgementListener { host.acks.add(it) }.also { it.relaysInput = host.relaying }) {
            host.clock = { testScheduler.currentTime }
            host.engine.runTurn(prompt).toList(host.drafts)
        }.also {
            runCurrent()
            assertEquals(1, host.inputs.size)
        }

    private class RefusingHost(private val response: suspend (Int) -> String) : TurnEngineTestStreamClient() {
        var generation = 1L
        var relaying = false
        var clock: () -> Long = { 0L }
        private var request = 0
        var ackAgent = "agent-1"
        var ackConversation = "conv-1"
        var ackRequest: String? = null
        var reuseRequestId = false
        val inputs = mutableListOf<AppServerCommand.Input>()
        val acks = mutableListOf<TurnInputAcknowledgement>()
        val drafts = mutableListOf<RuntimeEventDraft>()
        var plainInputs = 0
        val engine = AppServerTurnEngine(
            client = this,
            requestIdFactory = { if (reuseRequestId) "fixed" else "request-${++request}" },
            connectionGenerationProvider = { generation },
            terminalSettleQuietMs = 1,
            nowMs = { clock() },
        )
        val slot get() = requireNotNull(engine.leases.peek(TurnRuntimeKey("agent-1", "conv-1")))

        override suspend fun input(command: AppServerCommand.Input) {
            plainInputs++
        }

        override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
            inputs += command
            val raw = """
                {"type":"input_accepted","request_id":"${ackRequest ?: command.requestId}",
                 "runtime":{"agent_id":"$ackAgent","conversation_id":"$ackConversation"},${response(inputs.size)}}
            """.trimIndent()
            return assertIs<AppServerInboundFrame.InputAccepted>(AppServerProtocol.decodeFrame(raw, AppServerChannel.Control).frame)
        }
    }

    private companion object {
        const val RETRY_MS = 2_000L
        const val ACCEPTED_FIELDS = """"accepted":true,"disposition":"started""""
        const val UNAVAILABLE_FIELDS = """"accepted":false,"error":"placement_unavailable","retry_after_ms":2000"""
        val holder = "a".repeat(64)
        val other = "b".repeat(64)
        val foreignActive = """
            "accepted":false,"error":"not_holder: agent lives on $other",
            "placement":{"agent_id":"agent-1","holder_node_id":"$other",
            "epoch":{"n":2,"claimant":"$other"},"state":"active"}
        """.trimIndent().replace("\n", "")
        val placeless = """
            "accepted":false,"error":"not_holder: agent lives on none",
            "placement":{"agent_id":"agent-1","holder_node_id":null,
            "epoch":{"n":3,"claimant":"$other"},"state":"placeless"}
        """.trimIndent().replace("\n", "")
        val moving = """
            "accepted":false,"error":"not_holder: agent lives on $holder",
            "placement":{"agent_id":"agent-1","holder_node_id":"$holder",
            "epoch":{"n":1,"claimant":"$holder"},"state":"moving","retry_after_ms":2000}
        """.trimIndent().replace("\n", "")
    }
}
