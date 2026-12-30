package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.runtime.RuntimeEventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * letta-mobile-6vf4r (S3): a device that opens a conversation while another device's turn runs
 * gets that turn's `update_loop_status` replayed by the node. It must learn from it that a turn
 * runs (and see that turn end on the idle loop status), not drop it because it owns no turn.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class IrohObserverMidTurnJoinTest : IrohObserverFixture() {
    @Test
    fun aReplayedProcessingLoopStatusTellsTheJoiningDeviceATurnRuns() = testScope.runTest {
        val emitted = CopyOnWriteArrayList<ServerFrame>()
        val ingestor = observerIngestor(IrohTurnRegistry(), emitted)

        ingestor.ingestObserverFrame(
            ObserverFrameRequest(loopStatusFrame(LoopFrameSpec(AGENT, CONVERSATION, 1L, PROCESSING, listOf(RUN))), 1L),
        )

        val running = assertIs<ServerFrame.RunActivity>(emitted.singleOrNull(), "the joining device learns the turn runs: $emitted")
        assertEquals(CONVERSATION, running.conversationId)
        assertEquals(RUN, running.runId)
        assertEquals(PROCESSING, assertIs<RuntimeEventPayload.LoopPhaseChanged>(running.payload).status)
    }

    @Test
    fun theTurnLearnedFromTheReplayEndsOnTheIdleLoopStatus() = testScope.runTest {
        val emitted = CopyOnWriteArrayList<ServerFrame>()
        val ingestor = observerIngestor(IrohTurnRegistry(), emitted)

        ingestor.ingestObserverFrame(
            ObserverFrameRequest(loopStatusFrame(LoopFrameSpec(AGENT, CONVERSATION, 1L, PROCESSING, listOf(RUN))), 1L),
        )
        ingestor.ingestObserverFrame(
            ObserverFrameRequest(loopStatusFrame(LoopFrameSpec(AGENT, CONVERSATION, 2L, "WAITING_ON_INPUT")), 1L),
        )

        val done = assertIs<ServerFrame.TurnDone>(emitted.last(), "the idle loop status ends the observed turn")
        assertEquals(RUN, done.runId)
        assertEquals("completed", done.status)
    }

    @Test
    fun unknownDropsEvidenceWithoutSettling() = testScope.runTest {
        val emitted = CopyOnWriteArrayList<ServerFrame>()
        val ingestor = observerIngestor(IrohTurnRegistry(), emitted)
        for ((index, phase) in listOf(PROCESSING, "UNKNOWN", "WAITING_ON_INPUT").withIndex()) {
            val runs = if (index == 0) listOf(RUN) else emptyList()
            val frame = loopStatusFrame(LoopFrameSpec(AGENT, CONVERSATION, index + 1L, phase, runs))
            ingestor.ingestObserverFrame(ObserverFrameRequest(frame, 1L))
        }
        assertEquals(0, emitted.filterIsInstance<ServerFrame.TurnDone>().size)
    }

    private companion object {
        const val AGENT = "agent-1"
        const val CONVERSATION = "local-conv-95806427"
        const val RUN = "local-run-205"
        const val PROCESSING = "PROCESSING_API_RESPONSE"
    }
}
