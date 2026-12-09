package com.letta.mobile.data.runtime

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.runtime.delivery.DELIVERY_GATE_CLOSED_REASON
import com.letta.mobile.data.runtime.delivery.DeliveryFailureNotices
import com.letta.mobile.data.runtime.delivery.INPUT_DELIVERY_GATE_MS
import com.letta.mobile.data.runtime.delivery.INPUT_DELIVERY_UNCONFIRMED_REASON
import com.letta.mobile.data.runtime.delivery.InputAcceptance
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerInfoData
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.RuntimeEventDraft
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.runtime.RuntimeRunStatus
import com.letta.mobile.runtime.TurnCommand
import com.letta.mobile.runtime.TurnInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The 15 s delivery gate: a host that acknowledges every input but sends no `input_accepted`
 * within [INPUT_DELIVERY_GATE_MS] ends the turn as unconfirmed instead of leaving it live until the
 * idle watchdog. Hosts that never advertised acknowledgement keep the old behaviour.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEngineDeliveryGateTest {

    @Test
    fun aMissingAckFromAnAcknowledgingHostEndsTheTurnUnconfirmedAtTheGate() = runTest {
        val turn = startTurn(version = ACKNOWLEDGING_VERSION, ackGate = CompletableDeferred())

        advanceTimeBy(INPUT_DELIVERY_GATE_MS - 1)
        runCurrent()
        assertTrue(turn.isBusy, "the send is still live inside the gate")

        advanceTimeBy(2)
        runCurrent()
        turn.job.join()

        val last = turn.drafts.lastLifecycle()
        assertEquals(RuntimeRunStatus.Failed, last?.status)
        assertEquals(INPUT_DELIVERY_UNCONFIRMED_REASON, last?.reason)
        assertEquals(DeliveryFailureNotices.DELIVERY_UNCONFIRMED_KIND, terminalReasonKind(last?.reason))
        assertFalse(turn.isBusy, "an unconfirmed send is no longer live")
        assertTrue(testScheduler.currentTime < IDLE_TIMEOUT_MS, "the gate closes long before the watchdog")
    }

    @Test
    fun aHostThatNeverAdvertisedAcknowledgementKeepsTheTurnLivePastTheGate() = runTest {
        val turn = startTurn(version = null, ackGate = CompletableDeferred())

        advanceTimeBy(INPUT_DELIVERY_GATE_MS * 2)
        runCurrent()
        assertTrue(turn.isBusy, "without the capability a missing ack is not evidence of anything")

        turn.client.emitStreamDelta("assistant_message")
        turn.client.emitTurnFinished(TestRun("run-1"), turn = 1)
        advanceUntilIdle()
        turn.job.join()
        assertEquals(RuntimeRunStatus.Completed, turn.drafts.lastLifecycle()?.status)
    }

    @Test
    fun anOlderHostBelowTheAcknowledgementVersionKeepsTheTurnLive() = runTest {
        val turn = startTurn(version = PRE_ACK_VERSION, ackGate = CompletableDeferred())

        advanceTimeBy(INPUT_DELIVERY_GATE_MS * 2)
        runCurrent()

        assertTrue(turn.isBusy)
        turn.job.cancel()
    }

    @Test
    fun anAckInsideTheGateStartsTheTurnNormally() = runTest {
        val gate = CompletableDeferred<AppServerInboundFrame.InputAccepted>()
        val turn = startTurn(version = ACKNOWLEDGING_VERSION, ackGate = gate)

        advanceTimeBy(INPUT_DELIVERY_GATE_MS / 2)
        runCurrent()
        gate.complete(frames.inputAccepted(InputAckFixture.Started))
        runCurrent()
        advanceTimeBy(INPUT_DELIVERY_GATE_MS)
        runCurrent()
        assertTrue(turn.isBusy, "an acknowledged turn outlives the gate")

        turn.client.emitStreamDelta("assistant_message")
        turn.client.emitTurnFinished(TestRun("run-1"), turn = 1)
        advanceUntilIdle()
        turn.job.join()
        assertEquals(RuntimeRunStatus.Completed, turn.drafts.lastLifecycle()?.status)
    }

    @Test
    fun aClosedGateReadsAsUnacknowledgedWithTheGateReason() = runTest {
        val client = TurnEngineTestAckingClient(frames, InputAckFixture.Started).apply { ackGate = CompletableDeferred() }
        val input = command.toInputCommand(AppServerRuntimeScope(AGENT, CONVERSATION), externalToolRegistry = null)

        val acceptance = client.sendInputAwaitingAcceptance(input, TEST_INPUT_REQUEST_ID, INPUT_DELIVERY_GATE_MS)

        assertEquals(InputAcceptance.Unacknowledged(DELIVERY_GATE_CLOSED_REASON), acceptance)
    }

    @Test
    fun theAcknowledgementCapabilityStartsAtTheVersionThatSendsInputAccepted() {
        fun info(version: String) = AppServerInfoData(lettaCodeVersion = version)
        assertFalse(LettaCodeDeliveryGates.acknowledgesInputs(null))
        assertFalse(LettaCodeDeliveryGates.acknowledgesInputs(info(PRE_ACK_VERSION)))
        assertTrue(LettaCodeDeliveryGates.acknowledgesInputs(info("0.32.0")))
        assertTrue(LettaCodeDeliveryGates.acknowledgesInputs(info(ACKNOWLEDGING_VERSION)))
        assertFalse(LettaCodeDeliveryGates.acknowledgesInputs(info("not-a-version")))
    }

    private class RunningTurn(
        val client: TurnEngineTestAckingClient,
        val engine: AppServerTurnEngine,
        val drafts: List<RuntimeEventDraft>,
        val job: Job,
    ) {
        val isBusy: Boolean get() = engine.isBusy(AGENT, CONVERSATION)
    }

    private fun TestScope.startTurn(
        version: String?,
        ackGate: CompletableDeferred<AppServerInboundFrame.InputAccepted>,
    ): RunningTurn {
        val client = TurnEngineTestAckingClient(frames, InputAckFixture.Started).apply {
            this.ackGate = ackGate
            advertised.value = version?.let { AppServerInfoData(lettaCodeVersion = it) }
        }
        val engine = AppServerTurnEngine(
            client = client,
            requestIdFactory = { TEST_INPUT_REQUEST_ID },
            turnIdleTimeoutMs = IDLE_TIMEOUT_MS,
            terminalSettleQuietMs = 10,
            nowMs = { testScheduler.currentTime },
        )
        val drafts = mutableListOf<RuntimeEventDraft>()
        val job = launch { engine.runTurn(command).collect { drafts += it } }
        runCurrent()
        return RunningTurn(client, engine, drafts, job)
    }

    private companion object {
        const val AGENT = "agent-1"
        const val CONVERSATION = "conv-1"
        const val ACKNOWLEDGING_VERSION = "0.34.10"
        const val PRE_ACK_VERSION = "0.31.9"

        /** Far beyond the gate, so only the gate can end a silent turn in these tests. */
        const val IDLE_TIMEOUT_MS = 300_000L

        val frames = TurnEngineTestFrames(AppServerRuntimeScope(AGENT, CONVERSATION))
        val command = TurnCommand(
            backendId = BackendId("iroh-node-server"),
            runtimeId = RuntimeId("iroh-node:$AGENT:$CONVERSATION"),
            agentId = AgentId(AGENT),
            conversationId = ConversationId(CONVERSATION),
            input = TurnInput.UserMessage(localMessageId = "local-1", text = "hey"),
        )
    }
}
