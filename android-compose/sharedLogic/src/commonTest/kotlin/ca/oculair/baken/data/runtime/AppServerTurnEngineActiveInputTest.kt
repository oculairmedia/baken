package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.runtime.delivery.ActiveTurnInputSubmission
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerRequestFailedException
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlin.test.assertFailsWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEngineActiveInputTest {
    @Test
    fun declinedAbortAllowsFollowUpOnTheSameLease() = runTest {
        val first = TestRun("local-run-4")
        val current = TestRun("local-run-5")
        val turn = startHeldTurn {
            abort = { command ->
                assertEquals(first.id, command.runId)
                AppServerInboundFrame.AbortMessageResponse(
                    command.requestId.orEmpty(), command.runtime, aborted = command.runId == current.id, success = true,
                )
            }
        }
        turn.client.emitStreamDelta("tool_call_message", first)
        runCurrent()
        turn.client.emitStreamDelta("tool_call_message", current)
        runCurrent()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        try {
            val response = turn.engine.abort(first.id)
            assertEquals(false, requireNotNull(response).aborted)
            assertIs<ActiveTurnInputSubmission.Accepted>(
                turn.engine.submitInputToActiveTurn(followUp("next", "follow-up"), target),
            )
        } finally {
            turn.job.cancel()
        }
    }

    @Test fun uncertainAbortCleansOnlyEarlierInputs() = runTest {
        val removedItems = mutableListOf<String>()
        val turn = startHeldTurn {
            removed = { removedItems += it }
            abort = { error("lost abort answer") }
        }
        try {
            val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
            assertIs<ActiveTurnInputSubmission.Accepted>(turn.engine.submitInputToActiveTurn(followUp("before", "before"), target))
            assertFailsWith<IllegalStateException> { turn.engine.abort(null) }
            assertFollowUpStillAccepted(turn)
            turn.engine.observeQueueFrame(frames.updateQueue(QueueUpdateFixture.of(
                QueueItemFixture("pre-abort", "before", paused = true),
                QueueItemFixture("post-abort", "follow-up"),
            )))
            runCurrent()
            turn.engine.observeQueueFrame(frames.turnFinished(TestRun("run-1"), 1).copy(stopReason = "cancelled"))
            runCurrent()
            assertEquals(listOf("pre-abort"), removedItems)
        } finally {
            turn.job.cancel()
        }
    }

    @Test
    fun unsuccessfulAbortAllowsFollowUp() = runTest {
        val turn = startHeldTurn {
            abort = { command ->
                AppServerInboundFrame.AbortMessageResponse(
                    command.requestId.orEmpty(), command.runtime, aborted = true, success = false,
                )
            }
        }
        try {
            assertEquals(false, requireNotNull(turn.engine.abort(null)).success)
            assertFollowUpStillAccepted(turn)
        } finally {
            turn.job.cancel()
        }
    }

    @Test
    fun thrownAbortAllowsFollowUp() = runTest {
        val turn = startHeldTurn { abort = { error("abort failed") } }
        try {
            assertFailsWith<IllegalStateException> { turn.engine.abort(null) }
            assertFollowUpStillAccepted(turn)
        } finally {
            turn.job.cancel()
        }
    }

    @Test
    fun cancellingAbortCallerAllowsFollowUp() = runTest {
        val started = CompletableDeferred<Unit>()
        val turn = startHeldTurn { abort = { started.complete(Unit); awaitCancellation() } }
        try {
            val caller = launch { turn.engine.abort(null) }
            started.await()
            assertNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
            caller.cancelAndJoin()
            assertFollowUpStillAccepted(turn)
        } finally {
            turn.job.cancel()
        }
    }

    private suspend fun assertFollowUpStillAccepted(turn: HeldTurn) {
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        assertIs<ActiveTurnInputSubmission.Accepted>(
            turn.engine.submitInputToActiveTurn(followUp("next", "follow-up"), target),
        )
    }

    @Test
    fun acceptedFollowUpReusesHeldLeaseAndPreservesStopIdentity() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))

        val result = turn.engine.submitInputToActiveTurn(followUp("Stop", "stop-42"), target)

        assertIs<ActiveTurnInputSubmission.Accepted>(result)
        assertEquals(InputAcceptance.Started, result.disposition)
        assertTrue(turn.engine.isBusy("agent-1", "conv-1"), "follow-up must not replace or cancel the held lease")
        assertEquals(2, turn.client.acknowledgedInputs.size, "follow-up must not call runTurn")
        val message = (turn.client.acknowledgedInputs.last().payload as AppServerInputPayload.CreateMessage).messages.single()
        assertEquals("stop-42", message.clientMessageId, "the client_message_id is the stop identity")
        turn.job.cancel()
    }

    @Test
    fun pendingAndQueuedOwnerWaitsForItsOwnDequeueBeforeSteering() = runTest {
        val gate = CompletableDeferred<AppServerInboundFrame.InputAccepted>()
        val turn = startHeldTurn { ackGate = gate }
        val key = TurnRuntimeKey("agent-1", "conv-1")
        assertEquals(1, turn.client.acknowledgedInputs.size)
        assertNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))

        gate.complete(frames.inputAccepted(InputAckFixture.Queued))
        runCurrent()
        assertTrue(turn.engine.isQueued(key))
        assertNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        turn.client.emitUpdateQueue(QueueUpdateFixture.dequeued("another-input"))
        runCurrent()
        assertNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        assertEquals(1, turn.client.acknowledgedInputs.size)

        turn.client.emitUpdateQueue(QueueUpdateFixture.dequeued(ownerMessage.value))
        runCurrent()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        turn.client.ackGate = null
        val result = turn.engine.submitInputToActiveTurn(followUp("next", "after-dequeue"), target)
        assertEquals(ActiveTurnInputSubmission.Accepted(InputAcceptance.Started), result)
        assertEquals(2, turn.client.acknowledgedInputs.size)
        turn.job.cancel()
    }

    @Test
    fun matchingDequeueBeforeTheQueuedAcknowledgementStillPermitsSteering() = runTest {
        val gate = CompletableDeferred<AppServerInboundFrame.InputAccepted>()
        val turn = startHeldTurn { ackGate = gate }
        turn.client.emitUpdateQueue(QueueUpdateFixture.dequeued(ownerMessage.value))
        runCurrent()
        gate.complete(frames.inputAccepted(InputAckFixture.Queued))
        runCurrent()

        assertTrue(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage) != null)
        assertEquals(1, turn.client.acknowledgedInputs.size)
        turn.job.cancel()
    }

    @Test
    fun unacknowledgedOriginalDoesNotPermitSteering() = runTest {
        val turn = startHeldTurn { supportsAck = false }
        assertEquals(1, turn.client.plainInputs.size)
        assertNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        turn.job.cancel()
    }

    @Test
    fun replacementOwnerCannotCaptureThePreviousTurnsLease() = runTest {
        val turn = startHeldTurn()
        val message = followUp("follow-up", "next-input")
        val successor = MessageId("successor")
        assertNull(turn.engine.captureActiveTurnInputTarget(message, successor))

        val captured = requireNotNull(turn.engine.captureActiveTurnInputTarget(message, ownerMessage))
        val stale = captured.copy(ownerMessage = successor.value)
        assertEquals(
            ActiveTurnInputSubmission.NotActive("active_turn_is_stale"),
            turn.engine.submitInputToActiveTurn(message, stale),
        )
        assertEquals(1, turn.client.acknowledgedInputs.size)
        turn.job.cancel()
    }

    @Test
    fun connectionLossAfterSubmissionRemainsUnacknowledgedWithoutReplay() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        turn.client.ackFailure = AppServerRequestFailedException(IllegalStateException("transport disconnected"))

        val result = turn.engine.submitInputToActiveTurn(followUp("next", "unknown-1"), target)

        assertEquals(ActiveTurnInputSubmission.Unacknowledged("connection_lost"), result)
        assertEquals(2, turn.client.acknowledgedInputs.size)
        assertTrue(turn.client.plainInputs.isEmpty())
        turn.job.cancel()
    }

    @Test
    fun scopeMismatchDoesNotSendFollowUpToAnotherConversation() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        turn.engine.leases.peek(TurnRuntimeKey("agent-1", "conv-1"))!!.runtimeScope =
            AppServerRuntimeScope("agent-1", "other-conversation")

        val result = turn.engine.submitInputToActiveTurn(followUp("wrong scope", "scope-1"), target)

        assertEquals(ActiveTurnInputSubmission.NotActive("active_turn_is_stale"), result)
        assertEquals(1, turn.client.acknowledgedInputs.size)
        turn.job.cancel()
    }

    @Test
    fun staleLeaseOwnershipDoesNotSendFollowUp() = runTest {
        var generation = 0L
        val turn = startHeldTurn { generationProvider = { generation } }
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        generation = 1L

        val result = turn.engine.submitInputToActiveTurn(followUp("late", "stale-1"), target)

        assertEquals(ActiveTurnInputSubmission.NotActive("active_turn_is_stale"), result)
        assertEquals(1, turn.client.acknowledgedInputs.size)
        turn.job.cancel()
    }

    @Test
    fun serverRejectionIsReportedAndCanRetryTheSameIdentity() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        turn.client.ackGate = CompletableDeferred<AppServerInboundFrame.InputAccepted>().also {
            it.complete(frames.inputAccepted(InputAckFixture.rejected("queue closed")))
        }

        val result = turn.engine.submitInputToActiveTurn(followUp("retry", "retry-1"), target)

        assertEquals(
            ActiveTurnInputSubmission.Rejected(InputAcceptance.Rejected("queue closed")),
            result,
        )
        turn.client.ackGate = CompletableDeferred<AppServerInboundFrame.InputAccepted>().also {
            it.complete(frames.inputAccepted(InputAckFixture.Started))
        }
        assertIs<ActiveTurnInputSubmission.Accepted>(turn.engine.submitInputToActiveTurn(followUp("retry", "retry-1"), target))
        assertEquals(3, turn.client.acknowledgedInputs.size)
        turn.job.cancel()
    }

    @Test
    fun replayRetainsClientMessageIdForNativeDuplicateProtection() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        val replay = followUp("Stop", "stop-replay")

        assertIs<ActiveTurnInputSubmission.Accepted>(turn.engine.submitInputToActiveTurn(replay, target))
        assertIs<ActiveTurnInputSubmission.Accepted>(turn.engine.submitInputToActiveTurn(replay, target))

        val replayIds = turn.client.acknowledgedInputs.drop(1).map {
            (it.payload as AppServerInputPayload.CreateMessage).messages.single().clientMessageId
        }
        assertEquals(listOf("stop-replay", "stop-replay"), replayIds)
        turn.job.cancel()
    }

    @Test
    fun capturedOwnershipDoesNotRetargetFollowUpToSuccessorTurn() = runTest {
        val turn = startHeldTurn()
        val targetA = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial, ownerMessage))
        turn.job.cancel()
        turn.job.join()

        val turnB = launch { turn.engine.runTurn(initial).collect {} }
        runCurrent()

        assertEquals(
            ActiveTurnInputSubmission.NotActive("active_turn_is_stale"),
            turn.engine.submitInputToActiveTurn(followUp("late A", "a-input"), targetA),
        )
        assertEquals(2, turn.client.acknowledgedInputs.size)
        turnB.cancel()
    }

    private fun TestScope.startHeldTurn(
        configure: EngineConfig.() -> Unit = {},
    ): HeldTurn {
        val config = EngineConfig().apply(configure)
        val client = TurnEngineTestAckingClient(frames, InputAckFixture.Started).apply {
            ackGate = config.ackGate
            supportsAck = config.supportsAck
        }
        val engine = AppServerTurnEngine(
            client = object : AppServerClient by client {
                override suspend fun removeQueueItem(
                    command: AppServerCommand.RemoveQueueItem,
                ): AppServerInboundFrame.RemoveQueueItemResponse {
                    config.removed?.invoke(command.itemId)
                    return AppServerInboundFrame.RemoveQueueItemResponse(command.requestId, success = true, itemId = command.itemId)
                }
                override suspend fun abort(command: AppServerCommand.AbortMessage) =
                    config.abort?.invoke(command) ?: client.abort(command)
            },
            requestIdFactory = { "active-input-request" },
            connectionGenerationProvider = { config.generationProvider() },
            queueHygieneScope = backgroundScope,
            turnIdleTimeoutMs = 60_000L,
            nowMs = { testScheduler.currentTime },
        )
        val job = launch { engine.runTurn(initial).collect {} }
        runCurrent()
        return HeldTurn(client, engine, job)
    }

    private fun followUp(text: String, id: String) = initial.copy(
        input = TurnInput.UserMessage(localMessageId = id, text = text),
    )

    private class EngineConfig {
        var generationProvider: () -> Long = { 0L }
        var ackGate: CompletableDeferred<AppServerInboundFrame.InputAccepted>? = null
        var removed: ((String) -> Unit)? = null
        var supportsAck = true
        var abort: (suspend (AppServerCommand.AbortMessage) -> AppServerInboundFrame.AbortMessageResponse)? = null
    }

    private class HeldTurn(
        val client: TurnEngineTestAckingClient,
        val engine: AppServerTurnEngine,
        val job: Job,
    )

    private companion object {
        val frames = TurnEngineTestFrames(AppServerRuntimeScope("agent-1", "conv-1"))
        val ownerMessage = MessageId("initial-1")
        val initial = TurnCommand(
            backendId = BackendId("iroh-node-server"),
            runtimeId = RuntimeId("iroh-node:agent-1:conv-1"),
            agentId = AgentId("agent-1"),
            conversationId = ConversationId("conv-1"),
            input = TurnInput.UserMessage(localMessageId = ownerMessage.value, text = "start"),
        )
    }
}
