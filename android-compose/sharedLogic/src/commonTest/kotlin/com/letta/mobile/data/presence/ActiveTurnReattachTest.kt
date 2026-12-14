package com.letta.mobile.data.presence

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.runtime.SESSION_LOST_TERMINAL_REASON
import com.letta.mobile.runtime.RunId
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeRunStatus
import com.letta.mobile.runtime.ToolApprovalId
import com.letta.mobile.runtime.ToolCallId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * A turn the host keeps running after this client lost its stream, or that this client never saw start: the owner learns it
 * from the host's record, keyed by the journal's turn id (the sending client's logical run), and shows it until the host's
 * record ends it. No lock, timer or poll on the client.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActiveTurnReattachTest {
    private val conversation = ConversationId("conversation")
    private val agent = AgentId("agent")
    private val server = RunId("local-run-7")

    /** This client's own prompt: its journal turn id is the stream's logical run. */
    private val own = ActiveTurnIdentity("command", "runtime:command")

    private fun TestScope.session() = ActiveTurnSession(backgroundScope, now = { testScheduler.currentTime })

    private fun ActiveTurnSession.lifecycle(status: RuntimeRunStatus, reason: String? = null, bound: RunId? = server) =
        onEvent(
            ActiveTurnRuntimeEvent(
                conversation, agent, RuntimeEventPayload.RunLifecycleChanged(status, reason), RunId(own.runId), bound,
            ),
        )

    private fun ActiveTurnSession.host(
        turn: String = own.runId,
        run: RunId = server,
        ended: ActiveTurnTerminalKind? = null,
        agentId: AgentId = agent,
    ) = onHostTurn(conversation, agentId, ActiveTurnHostReport(RunId(turn), run, ended))

    @Test
    fun aRecycledServerRunBindsTheNewStreamWithoutRevivingThePreviousTurn() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.lifecycle(RuntimeRunStatus.Started)
        session.lifecycle(RuntimeRunStatus.Completed)
        val next = ActiveTurnIdentity("next", "runtime:next")
        session.onEvent(
            ActiveTurnRuntimeEvent(
                conversation, agent, RuntimeEventPayload.RunLifecycleChanged(RuntimeRunStatus.Started),
                RunId(next.runId), server,
            ),
        )
        session.lifecycle(RuntimeRunStatus.Cancelled)
        session.onEvent(
            ActiveTurnRuntimeEvent(conversation, agent, RuntimeEventPayload.RunLifecycleChanged(RuntimeRunStatus.Cancelled), server),
        )
        assertEquals(next, owner.state.value.identity())
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        assertEquals(server.value, session.serverRunId(conversation, next))
        assertNull(session.serverRunId(conversation, own))
        session.close()
    }

    @Test
    fun aLostStreamDetachesTheTurnAndTheHostsRecordReopensTheSameTurn() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.lifecycle(RuntimeRunStatus.Started)
        assertEquals(own, owner.state.value.identity())

        session.lifecycle(RuntimeRunStatus.Failed, SESSION_LOST_TERMINAL_REASON)
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase)
        assertEquals(ActiveTurnTerminalKind.Detached, owner.outcome.value, "a lost stream is not the turn's end")

        session.host()
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        assertEquals(own, owner.state.value.identity(), "the same turn reopens, not a second one")
        assertNull(owner.outcome.value)
        assertEquals(server.value, session.serverRunId(conversation, own), "Stop names the exact server run")

        session.host(ended = ActiveTurnTerminalKind.Cancelled)
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase)
        assertEquals(ActiveTurnTerminalKind.Cancelled, owner.outcome.value)
        session.close()
    }

    @Test
    fun aRealFailureRetiresTheTurnSoTheHostsRecordCannotReopenIt() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.lifecycle(RuntimeRunStatus.Started)
        session.lifecycle(RuntimeRunStatus.Failed, "Model provider error: overloaded")
        assertEquals(ActiveTurnTerminalKind.Failed, owner.outcome.value)

        session.host()
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase, "a stale record never revives an ended turn")
        session.close()
    }

    @Test
    fun aClientThatNeverSawTheTurnStartShowsItFromTheHostsRecordUntilTheRecordEndsIt() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.host(turn = "turn-a")
        val turn = ActiveTurnIdentity("turn-a", "runtime:turn-a")
        assertEquals(turn, owner.state.value.identity())
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        assertEquals(server.value, session.serverRunId(conversation, turn))

        session.host(turn = "turn-a")
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase, "a repeated record is a duplicate")

        session.host(turn = "turn-a", ended = ActiveTurnTerminalKind.Finished)
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase)
        session.host(turn = "turn-a")
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase, "an ended turn stays ended")
        session.close()
    }

    @Test
    fun theRecordOfThisClientsOwnPromptBindsItsRunBeforeTheStreamNamesIt() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.lifecycle(RuntimeRunStatus.Started, bound = null)

        session.host()
        assertEquals(own, owner.state.value.identity(), "the journal's turn id is this client's own turn")
        assertEquals(server.value, session.serverRunId(conversation, own))
        session.close()
    }

    @Test
    fun aRecordOfAnotherTurnWhileOneRunsHereNeitherTakesItsPlaceNorNamesItsRun() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.lifecycle(RuntimeRunStatus.Started, bound = null)

        session.host(turn = "turn-old", run = RunId("local-run-6"))
        assertEquals(own, owner.state.value.identity(), "a stale record never replaces the turn this client started")
        session.host(turn = "turn-old", run = RunId("local-run-6"), ended = ActiveTurnTerminalKind.Finished)
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase, "nor does its end close this client's turn")

        session.lifecycle(RuntimeRunStatus.Running)
        assertEquals(server.value, session.serverRunId(conversation, own), "Stop names this turn's own run")
        session.close()
    }

    @Test
    fun aRecordSeenBeforeTheStreamsOwnStartIsTheSameTurn() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.host()
        session.lifecycle(RuntimeRunStatus.Started, bound = null)
        session.lifecycle(RuntimeRunStatus.Running)
        assertEquals(own, owner.state.value.identity())

        session.lifecycle(RuntimeRunStatus.Failed, SESSION_LOST_TERMINAL_REASON)
        session.host()
        assertEquals(own, owner.state.value.identity())
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        session.close()
    }

    @Test
    fun aTurnFollowedOnlyThroughTheHostsRecordMovesToItsNewerRun() = runTest {
        val session = session()
        session.owner(conversation, agent)
        session.host(turn = "turn-a")
        val next = RunId("local-run-8")

        session.host(turn = "turn-a", run = next)
        assertEquals(next.value, session.serverRunId(conversation, ActiveTurnIdentity("turn-a", "runtime:turn-a")))
        session.close()
    }

    @Test
    fun aLiveStreamKeepsTheRunItNamed() = runTest {
        val session = session()
        session.owner(conversation, agent)
        session.lifecycle(RuntimeRunStatus.Started)

        session.host(run = RunId("local-run-6"))
        assertEquals(server.value, session.serverRunId(conversation, own), "a record lagging the stream never rebinds it")
        session.close()
    }

    @Test
    fun aRecycledServerRunStartsANewTurnInsteadOfMatchingAnEndedOne() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        val recycled = RunId("local-run-1")
        session.host(turn = "turn-a", run = recycled)
        session.host(turn = "turn-a", run = recycled, ended = ActiveTurnTerminalKind.Finished)

        session.host(turn = "turn-b", run = recycled)
        assertEquals(ActiveTurnIdentity("turn-b", "runtime:turn-b"), owner.state.value.identity())
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase, "a restarted host's reused run id still shows Stop")
        session.close()
    }

    @Test
    fun aTurnTheHostStoppedWatchingDetachesAndReopensOnTheNextRecord() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.host(turn = "turn-a")

        session.host(turn = "turn-a", ended = ActiveTurnTerminalKind.Detached)
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase)
        assertEquals(ActiveTurnTerminalKind.Detached, owner.outcome.value)

        session.host(turn = "turn-a")
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        session.close()
    }

    @Test
    fun anEndingRecordOfATurnThisOwnerNeverSawChangesNothing() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.lifecycle(RuntimeRunStatus.Started)

        session.host(turn = "turn-x", run = RunId("local-run-99"), ended = ActiveTurnTerminalKind.Cancelled)
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase, "a record never ends whatever turn is current")
        session.close()
    }

    @Test
    fun aRecordForAnotherAgentsConversationIsRefused() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.host(agentId = AgentId("someone-else"))
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase)
        session.close()
    }

    @Test
    fun aStopBegunBeforeADetachNeverClearsAStopSentAfterTheTurnReopens() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.host(turn = "turn-a")
        val turn = ActiveTurnIdentity("turn-a", "runtime:turn-a")
        owner.interrupt(turn, "stop-1") { awaitCancellation() }
        runCurrent()
        advanceTimeBy(DETACH_AT_MS)
        session.host(turn = "turn-a", ended = ActiveTurnTerminalKind.Detached)
        advanceTimeBy(REOPEN_AFTER_MS)
        session.host(turn = "turn-a")
        advanceTimeBy(SECOND_STOP_AFTER_MS)
        owner.interrupt(turn, "stop-2") { awaitCancellation() }
        runCurrent()

        advanceTimeBy(PAST_FIRST_DEADLINE_MS)
        assertEquals(ActiveTurnPhase.Cancelling, owner.state.value.phase, "the first Stop's deadline is not the second's")
        assertNull(owner.outcome.value)

        advanceTimeBy(PAST_SECOND_DEADLINE_MS)
        assertEquals(ActiveTurnTerminalKind.LocalClear, owner.outcome.value, "an unresolved Stop still clears at its own deadline")
        session.close()
    }

    @Test
    fun anApprovalAnsweredAcrossADetachAndReopenReportsTheHostsAcceptanceWithoutThrowing() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.host(turn = "turn-a")
        val turn = ActiveTurnIdentity("turn-a", "runtime:turn-a")
        val accepted = CompletableDeferred<Boolean>()
        owner.awaitApproval(turn, ActiveTurnApproval(ToolApprovalId("request"), ToolCallId("call")) { accepted.await() })
        val submission = async { owner.submitApproval(turn, ToolApprovalId("request"), true) }
        runCurrent()

        session.host(turn = "turn-a", ended = ActiveTurnTerminalKind.Detached)
        session.host(turn = "turn-a")
        accepted.complete(true)
        runCurrent()

        assertTrue(submission.await(), "the host has the answer")
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase, "the reopened turn shows only what the host reports")
        session.close()
    }

    @Test
    fun aQueuedStopDoesNotAbortTheReopenedTurn() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        session.host()
        val sent = mutableListOf<String>()
        owner.interrupt(own, "first") { sent.add("first") }
        session.host(ended = ActiveTurnTerminalKind.Detached)
        session.host()
        owner.interrupt(own, "second") { sent.add("second") }
        runCurrent()

        assertEquals(listOf("second"), sent)
        session.close()
    }

    @Test
    fun anOldSubmissionCannotReleaseTheReopenedRequestsReservation() = runTest {
        val session = session()
        val owner = session.owner(conversation, agent)
        val id = ToolApprovalId("request")
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Boolean>()
        session.host()
        owner.awaitApproval(own, ActiveTurnApproval(id, ToolCallId("original")) { first.await() })
        val original = async { owner.submitApproval(own, id, true) }
        runCurrent()

        session.host(ended = ActiveTurnTerminalKind.Detached)
        session.host()
        var submissions = 0
        owner.awaitApproval(own, ActiveTurnApproval(id, ToolCallId("replacement")) {
            submissions += 1
            if (submissions == 1) second.await() else true
        })
        val replacement = async { owner.submitApproval(own, id, true) }
        runCurrent()
        first.complete(true)
        assertTrue(original.await())

        assertFalse(owner.submitApproval(own, id, false))
        assertEquals(1, submissions)
        second.complete(true)
        assertTrue(replacement.await())
        session.close()
    }

    private companion object {
        const val DETACH_AT_MS = 5_000L
        const val REOPEN_AFTER_MS = 5_000L
        const val SECOND_STOP_AFTER_MS = 19_000L
        const val PAST_FIRST_DEADLINE_MS = 1_500L
        const val PAST_SECOND_DEADLINE_MS = 30_000L
    }
}
