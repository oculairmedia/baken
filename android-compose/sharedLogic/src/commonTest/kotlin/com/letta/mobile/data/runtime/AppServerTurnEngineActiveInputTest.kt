package com.letta.mobile.data.runtime

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.runtime.delivery.InputAcceptance
import com.letta.mobile.data.runtime.delivery.ActiveTurnInputSubmission
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerInputPayload
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.runtime.TurnCommand
import com.letta.mobile.runtime.TurnInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEngineActiveInputTest {
    @Test
    fun successorBeforeRelayCaptureCannotAcceptThePreviousTurnsInput() = runTest {
        val turn = startHeldTurn()
        val late = followUp("late", "late-1")
        assertTrue(turn.engine.captureActiveTurnInputTarget(late, "initial-1") != null)
        turn.job.cancel()
        turn.job.join()
        val successor = launch { turn.engine.runTurn(followUp("next", "next-2")).collect {} }
        runCurrent()
        assertTrue(turn.engine.captureActiveTurnInputTarget(late, "next-2") != null)
        assertEquals(null, turn.engine.captureActiveTurnInputTarget(late, "initial-1"))
        assertEquals(2, turn.client.acknowledgedInputs.size)
        successor.cancel()
    }

    @Test
    fun acceptedFollowUpReusesHeldLeaseAndPreservesStopIdentity() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial))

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
    fun scopeMismatchDoesNotSendFollowUpToAnotherConversation() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial))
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
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial))
        generation = 1L

        val result = turn.engine.submitInputToActiveTurn(followUp("late", "stale-1"), target)

        assertEquals(ActiveTurnInputSubmission.NotActive("active_turn_is_stale"), result)
        assertEquals(1, turn.client.acknowledgedInputs.size)
        turn.job.cancel()
    }

    @Test
    fun serverRejectionIsReportedAndCanRetryTheSameIdentity() = runTest {
        val turn = startHeldTurn()
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial))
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
        val target = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial))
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
        val targetA = requireNotNull(turn.engine.captureActiveTurnInputTarget(initial))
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
        val client = TurnEngineTestAckingClient(frames, InputAckFixture.Started)
        val engine = AppServerTurnEngine(
            client = client,
            requestIdFactory = { "active-input-request" },
            connectionGenerationProvider = { config.generationProvider() },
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
    }

    private class HeldTurn(
        val client: TurnEngineTestAckingClient,
        val engine: AppServerTurnEngine,
        val job: Job,
    )

    private companion object {
        val frames = TurnEngineTestFrames(AppServerRuntimeScope("agent-1", "conv-1"))
        val initial = TurnCommand(
            backendId = BackendId("iroh-node-server"),
            runtimeId = RuntimeId("iroh-node:agent-1:conv-1"),
            agentId = AgentId("agent-1"),
            conversationId = ConversationId("conv-1"),
            input = TurnInput.UserMessage(localMessageId = "initial-1", text = "start"),
        )
    }
}
