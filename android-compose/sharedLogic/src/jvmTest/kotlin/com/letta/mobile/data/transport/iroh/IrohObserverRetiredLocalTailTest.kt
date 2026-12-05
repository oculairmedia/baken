package com.letta.mobile.data.transport.iroh

import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.transport.ServerFrame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * letta-mobile-ymdw7: the observer stream's copy of a local turn's ending can arrive after the engine
 * published that turn's terminal and retired it. In CI (run 47517560662) the late, unstamped
 * `stop_reason` was projected as passive traffic and became a second TurnDone with an empty turn id;
 * `consecutiveMultiTurnWithLatencyPasses` counted it as turn 2's terminal and asserted before turn 2's
 * reply arrived. A retired local turn's tail must not publish another terminal, and nothing else may
 * be swallowed in its name.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class IrohObserverRetiredLocalTailTest : IrohObserverFixture() {

    private val stopReason = """{"message_type":"stop_reason","stop_reason":"end_turn"}"""

    private fun retiredLocalTurn(registry: IrohTurnRegistry, otid: String = "otid-1"): IrohActiveTurn {
        val turn = assertIs<IrohTryStartResult.Started>(
            registry.tryStart(
                IrohTurnRequest(
                    IrohTurnToken(IrohConversationId("conv-1"), 1L, IrohTurnId("iroh-turn-$otid")),
                    IrohRunId("iroh-run-$otid"),
                    IrohAgentId("agent-1"),
                    localMessageId = MessageId(otid),
                ),
            ),
        ).turn
        val publication = IrohTerminalPublication(turn, IrohTerminalStatus("completed"), IrohTerminalSource.Engine)
        assertTrue(registry.claimTerminal(publication))
        assertTrue(registry.retireClaimed(publication))
        return turn
    }

    @Test
    fun lateUnstampedStopReasonOfARetiredLocalTurnPublishesNoSecondTerminal() = testScope.runTest {
        val emitted = CopyOnWriteArrayList<ServerFrame>()
        val registry = IrohTurnRegistry()
        retiredLocalTurn(registry)
        val ingestor = observerIngestor(registry, emitted)

        ingestor.ingestObserverFrame(ObserverFrameRequest(streamDelta("agent-1", "conv-1", 1L, stopReason), 1L))

        assertTrue(emitted.isEmpty(), "the retired turn's tail must not end anything; got ${emitted.map { it::class.simpleName }}")
    }

    @Test
    fun lateFrameStampedWithTheRetiredTurnIdIsItsTail() = testScope.runTest {
        val emitted = CopyOnWriteArrayList<ServerFrame>()
        val registry = IrohTurnRegistry()
        retiredLocalTurn(registry)
        val ingestor = observerIngestor(registry, emitted)

        val lateReply = """{"message_type":"assistant_message","id":"m1","logical_message_id":"lm-1",""" +
            """"turn_id":"otid-1","text_seq":1,"content":"late"}"""
        ingestor.ingestObserverFrame(ObserverFrameRequest(streamDelta("agent-1", "conv-1", 1L, lateReply), 1L))
        ingestor.ingestObserverFrame(ObserverFrameRequest(streamDelta("agent-1", "conv-1", 2L, stopReason), 1L))

        assertTrue(emitted.isEmpty(), "got ${emitted.map { it::class.simpleName }}")
    }

    @Test
    fun onlyTheFirstUnstampedTerminalAfterRetirementIsSwallowed() = testScope.runTest {
        val emitted = CopyOnWriteArrayList<ServerFrame>()
        val registry = IrohTurnRegistry()
        retiredLocalTurn(registry)
        val ingestor = observerIngestor(registry, emitted)

        ingestor.ingestObserverFrame(ObserverFrameRequest(streamDelta("agent-1", "conv-1", 1L, stopReason), 1L))
        // A turn the App Server starts by itself afterwards still ends.
        ingestor.ingestObserverFrame(ObserverFrameRequest(streamDelta("agent-1", "conv-1", 2L, stopReason), 1L))

        assertEquals(1, emitted.count { it is ServerFrame.TurnDone })
    }

    @Test
    fun anotherTurnsTrafficEndsTheRetiredTurnsClaim() = testScope.runTest {
        val emitted = CopyOnWriteArrayList<ServerFrame>()
        val registry = IrohTurnRegistry()
        retiredLocalTurn(registry)
        val ingestor = observerIngestor(registry, emitted)

        val otherReply = """{"message_type":"assistant_message","id":"m2","logical_message_id":"lm-2",""" +
            """"turn_id":"turn-other","text_seq":1,"content":"other"}"""
        ingestor.ingestObserverFrame(ObserverFrameRequest(streamDelta("agent-1", "conv-1", 1L, otherReply), 1L))
        ingestor.ingestObserverFrame(ObserverFrameRequest(streamDelta("agent-1", "conv-1", 2L, stopReason), 1L))

        assertEquals("turn-other", emitted.filterIsInstance<ServerFrame.TurnDone>().single().turnId)
    }
}
