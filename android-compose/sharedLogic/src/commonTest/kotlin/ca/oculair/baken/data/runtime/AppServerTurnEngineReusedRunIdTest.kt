package ca.oculair.baken.data.runtime

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/**
 * App Server run ids start over at 1 when it restarts, and the host uses the run id as `turn_id`. A turn whose
 * run id this conversation has already finished must still complete once the server names it as this input's run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEngineReusedRunIdTest {
    private val client = TurnEngineTestStreamClient()
    private var generation = 0L
    private var terminals = 0
    private val engine = AppServerTurnEngine(client = client, connectionGenerationProvider = { generation })
    private val untagged = TestRun(null)

    /** The relay's `turn_finished`: its turn id is the run id. */
    private fun TestRun.relayFinished(key: String = "terminal-${++terminals}") =
        turnFinished(1).copy(turnId = AppServerTurnId(requireNotNull(id)), idempotencyKey = key)

    private suspend fun TestScope.finishRunTwoThenRestartTheHost() {
        engine.runTurn(TestInput.Local1.command()).test {
            awaitStarted()
            client.emit(TestLoopState.ProcessingApiResponse.bound(listOf(run2), run2 to TestInput.Local1))
            client.emit(run2.assistantDelta())
            client.emit(run2.relayFinished(EARLIER_TERMINAL))
            assertEquals(run2.id, awaitTerminalDraft().runId?.value)
            awaitComplete()
        }
        generation++
    }

    /** How a new turn ends when the server gives it run 2 again; null while it is still busy. */
    private suspend fun TestScope.endOfReusedRun(frames: suspend () -> Unit): RuntimeRunStatus? {
        finishRunTwoThenRestartTheHost()
        var end: RuntimeRunStatus? = null
        engine.runTurn(TestInput.Local2.command()).test {
            awaitStarted()
            frames()
            advanceTimeBy(SETTLE_WINDOW_PASSED_MS)
            if (engine.isBusy("agent-1", "conv-1")) {
                cancelAndIgnoreRemainingEvents()
            } else {
                end = awaitTerminalDraft().runLifecycleStatus()
                awaitComplete()
            }
        }
        return end
    }

    @Test
    fun completesWhenTheRunIsBoundBeforeItsDeltas() = runTest {
        val end = endOfReusedRun {
            client.emit(TestLoopState.ProcessingApiResponse.bound(listOf(run2), run2 to TestInput.Local2))
            client.emit(run2.assistantDelta())
            client.emit(TestLoopState.WaitingOnInput.bound(emptyList(), run2 to TestInput.Local2))
            client.emit(run2.relayFinished())
        }
        assertEquals(RuntimeRunStatus.Completed, end, "the reused run is this input's own")
    }

    @Test
    fun completesWhenTheRunIsBoundOnlyByTheClosingIdleStatus() = runTest {
        val end = endOfReusedRun {
            client.emit(run2.assistantDelta())
            client.emit(TestLoopState.WaitingOnInput.bound(emptyList(), run2 to TestInput.Local2))
            client.emit(run2.relayFinished())
        }
        assertEquals(RuntimeRunStatus.Completed, end, "the reused run is this input's own")
    }

    @Test
    fun completesWhenDeltasCarryNoRunId() = runTest {
        val end = endOfReusedRun {
            client.emit(untagged.assistantDelta())
            client.emit(TestLoopState.WaitingOnInput.bound(emptyList(), run2 to TestInput.Local2))
            client.emit(run2.relayFinished())
        }
        assertEquals(RuntimeRunStatus.Completed, end, "the reused run is this input's own")
    }

    /** The server replays an unacknowledged terminal after a reconnect, under the key it was first sent with. */
    @Test
    fun aReplayUnderTheSameRunIdCannotEndTheNewTurnOnceItIsBound() = runTest {
        finishRunTwoThenRestartTheHost()
        engine.runTurn(TestInput.Local2.command()).test {
            awaitStarted()
            client.emit(TestLoopState.ProcessingApiResponse.bound(listOf(run2), run2 to TestInput.Local2))
            client.emit(run2.assistantDelta())
            client.emit(run2.relayFinished(EARLIER_TERMINAL))
            advanceTimeBy(SETTLE_WINDOW_PASSED_MS)
            assertTrue(engine.isBusy("agent-1", "conv-1"), "the replay belongs to the earlier run")
            client.emit(run2.relayFinished())
            assertEquals(run2.id, awaitTerminalDraft().runId?.value)
            awaitComplete()
        }
    }

    @Test
    fun aReplayedTerminalOfTheEarlierRunStillCannotEndTheNewTurn() = runTest {
        finishRunTwoThenRestartTheHost()
        engine.runTurn(TestInput.Local2.command()).test {
            awaitStarted()
            client.emit(TestLoopState.WaitingOnInput.bound(emptyList(), run2 to TestInput.Local1))
            client.emit(run2.relayFinished())
            client.emit(run2.stopDelta())
            advanceTimeBy(SETTLE_WINDOW_PASSED_MS)
            assertTrue(engine.isBusy("agent-1", "conv-1"), "nothing has named this input's run yet")
            client.emit(TestLoopState.ProcessingApiResponse.bound(listOf(run3), run3 to TestInput.Local2))
            client.emit(run2.relayFinished())
            assertTrue(engine.isBusy("agent-1", "conv-1"), "the earlier run is still finished")
            client.emit(run3.assistantDelta())
            client.emit(run3.relayFinished())
            assertEquals(run3.id, awaitTerminalDraft().runId?.value)
            awaitComplete()
        }
    }

    private suspend fun ReceiveTurbine<RuntimeEventDraft>.awaitStarted() {
        val started = assertIs<RuntimeEventPayload.RunLifecycleChanged>(awaitItem().payload)
        assertEquals(RuntimeRunStatus.Started, started.status)
    }

    /** The `client_message_id`s a turn sends; the server maps each run to the one it consumed. */
    private enum class TestInput(val clientMessageId: String) {
        Local1("local-1"),
        Local2("local-2"),
        ;

        fun command() = TurnCommand(
            backendId = BackendId("backend-1"),
            runtimeId = RuntimeId("runtime-1"),
            agentId = AgentId("agent-1"),
            conversationId = ConversationId("conv-1"),
            input = TurnInput.UserMessage(localMessageId = clientMessageId, text = "hello"),
        )
    }

    /** This loop state with [activeRuns] running and each run mapped to the input it consumed. */
    private fun TestLoopState.bound(activeRuns: List<TestRun>, vararg consumed: Pair<TestRun, TestInput>) =
        frame(activeRuns).let { status ->
            val mapping = consumed.associate { (run, input) -> requireNotNull(run.id) to listOf(input.clientMessageId) }
            status.copy(loopStatus = status.loopStatus.copy(clientMessageIdsByRunId = mapping))
        }

    private companion object {
        const val SETTLE_WINDOW_PASSED_MS = 5_000L
        const val EARLIER_TERMINAL = "terminal-of-the-earlier-run"
        val run2 = TestRun("run-2")
        val run3 = TestRun("run-3")
    }
}
