package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnLeasePhase
import ca.oculair.baken.data.turn.TurnReleaseReason

import ca.oculair.baken.data.runtime.settle.UnsettledTurns
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest

/**
 * A released lease whose server turn may still run is reported as unsettled until the server
 * confirms the turn is over, so quiescence cannot report idle for it.
 */
class OrphanAbortSettlementTest {
    @Test
    fun aConfirmedAbortSettlesTheTurn() = runTest {
        assertTrue(aborter { response(success = true, aborted = true) }.abortIfOrphaned(facts()))
        assertTrue(aborter { response(success = true, aborted = false) }.abortIfOrphaned(facts()))
    }

    @Test
    fun aRefusedFailedOrTimedOutAbortLeavesTheTurnUnsettled() = runTest {
        assertFalse(aborter { response(success = false, aborted = false) }.abortIfOrphaned(facts()))
        assertFalse(aborter { error("socket closed") }.abortIfOrphaned(facts()))
        assertFalse(aborter { awaitCancellation() }.abortIfOrphaned(facts()))
    }

    @Test
    fun aTurnThatWasNotAbortedStaysUnsettledWithoutABlindAbort() = runTest {
        val calls = mutableListOf<String?>()
        val aborter = aborter { runId ->
            calls += runId
            response(success = true, aborted = true)
        }

        // No run id on a cancellation: no run-id-less abort goes out, and the turn may still run.
        assertFalse(aborter.abortIfOrphaned(facts(runId = null)))
        // An earlier abort was already requested: not resent, and not confirmed here.
        assertFalse(aborter.abortIfOrphaned(facts(abortAlreadyRequested = true)))
        assertEquals(emptyList(), calls)
    }

    @Test
    fun aTurnThatCannotOutliveTheReleaseIsSettledWithoutAnAbort() = runTest {
        val aborter = aborter { error("no abort expected") }

        assertTrue(aborter.abortIfOrphaned(facts(reason = TurnReleaseReason.NORMAL_COMPLETION)))
        assertTrue(aborter.abortIfOrphaned(facts(generationSuperseded = true)))
        assertTrue(aborter.abortIfOrphaned(facts(phase = TurnLeasePhase.Queued)))
        assertTrue(aborter.abortIfOrphaned(facts(lastTerminal = "completed", lastTerminalSource = "server")))
        assertTrue(aborter.abortIfOrphaned(facts(cause = TurnHandoverCancellation())))
    }

    @Test
    fun unsettledKeysLastUntilSettledOrTheirConnectionIsReplaced() {
        var generation = 1L
        val unsettled = UnsettledTurns<TurnRuntimeKey> { generation }
        val first = TurnRuntimeKey("agent-1", "conv-1")
        val second = TurnRuntimeKey("agent-1", "conv-2")

        unsettled.note(first, 1L)
        unsettled.note(second, 1L)
        assertEquals(setOf(first, second), unsettled.keys())

        unsettled.settle(first)
        assertEquals(setOf(second), unsettled.keys())

        generation = 2L
        assertEquals(emptySet(), unsettled.keys())
    }

    private fun aborter(
        respond: suspend (runId: String?) -> AppServerInboundFrame.AbortMessageResponse,
    ) = OrphanedTurnAborter(
        abort = { _, _, runId -> respond(runId) },
        noteSettled = { _, _ -> },
        timeoutMs = 1_000L,
    )

    private fun response(success: Boolean, aborted: Boolean) = AppServerInboundFrame.AbortMessageResponse(
        requestId = "req-1",
        runtime = AppServerRuntimeScope(agentId = "agent-1", conversationId = "conv-1"),
        aborted = aborted,
        success = success,
    )

    @Suppress("LongParameterList")
    private fun facts(
        phase: TurnLeasePhase = TurnLeasePhase.Streaming,
        runId: String? = "run-1",
        reason: String = TurnReleaseReason.CANCELLATION,
        cause: Throwable? = null,
        lastTerminal: String? = null,
        lastTerminalSource: String? = null,
        generationSuperseded: Boolean = false,
        abortAlreadyRequested: Boolean = false,
    ) = LeaseReleaseFacts(
        key = TurnRuntimeKey("agent-1", "conv-1"),
        leaseToken = 1L,
        releaseReason = reason,
        releaseCause = cause,
        phase = phase,
        runId = runId,
        lastTerminal = lastTerminal,
        lastTerminalSource = lastTerminalSource,
        generationSuperseded = generationSuperseded,
        abortAlreadyRequested = abortAlreadyRequested,
    )
}
