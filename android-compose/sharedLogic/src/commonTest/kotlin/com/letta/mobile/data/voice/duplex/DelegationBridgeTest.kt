package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.duplex.wire.DelegationId
import com.letta.mobile.data.voice.duplex.wire.DelegationKind
import com.letta.mobile.data.voice.duplex.wire.DuplexEvent
import com.letta.mobile.data.voice.duplex.wire.DuplexTurn
import com.letta.mobile.data.voice.duplex.wire.HelperStage
import com.letta.mobile.data.voice.duplex.wire.PlaybackEpoch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DelegationBridgeTest {
    private fun delegate(turn: Long, id: String = "d$turn") =
        DuplexEvent.Delegate(DelegationId(id), DuplexTurn(turn), DelegationKind.LOOKUP, "question $turn")

    /** An agent whose replies the test releases; [ignoreCancel] keeps replying even when cancelled. */
    private class Agent(val ignoreCancel: Boolean = false) : DelegationAnswerer {
        val asked = mutableListOf<String>()
        val replies = mutableMapOf<String, CompletableDeferred<String>>()

        override suspend fun answer(question: String): String {
            asked += question
            val reply = replies.getOrPut(question) { CompletableDeferred() }
            return if (ignoreCancel) withContext(NonCancellable) { reply.await() } else reply.await()
        }

        fun reply(question: String, text: String) {
            replies.getOrPut(question) { CompletableDeferred() }.complete(text)
        }
    }

    private class Harness(test: TestScope, val agent: Agent = Agent()) {
        val sent = mutableListOf<DelegationOutcome>()
        val bridge = DelegationBridge(test.backgroundScope, agent) { sent += it }
    }

    @Test
    fun theAnswerGoesBackWithTheDelegationsIdAndTurn() = runTest {
        val h = Harness(this)
        h.bridge.onDelegate(delegate(5, id = "abc"))
        runCurrent()
        assertEquals(listOf("question 5"), h.agent.asked, "the question goes to the agent")
        h.agent.reply("question 5", "It is sunny.")
        runCurrent()
        val answered = assertIs<DelegationOutcome.Answered>(h.sent.single())
        assertEquals(DelegationId("abc"), answered.event.id)
        assertEquals(DuplexTurn(5), answered.event.turn)
        assertEquals("It is sunny.", answered.answer)
    }

    @Test
    fun aFailedReplyIsSentAsAnError() = runTest {
        val h = Harness(this)
        val failing = DelegationBridge(backgroundScope, { throw DelegationFailure("run_failed") }) { h.sent += it }
        failing.onDelegate(delegate(2))
        runCurrent()
        assertEquals("run_failed", assertIs<DelegationOutcome.Failed>(h.sent.single()).reason)
    }

    @Test
    fun aFlushForTheTurnCancelsItsDelegationAndNoLateAnswerIsSent() = runTest {
        val h = Harness(this, Agent(ignoreCancel = true))
        h.bridge.onDelegate(delegate(3))
        runCurrent()
        h.bridge.onEvent(DuplexEvent.Flush(PlaybackEpoch(1), DuplexTurn(3), 0.0, 1.0))
        h.agent.reply("question 3", "too late")
        runCurrent()
        assertEquals(emptyList(), h.sent)
    }

    @Test
    fun interruptedDroppedOrCancelledHelperEventsSupersedeTheTurn() = runTest {
        for (stage in listOf(HelperStage.INTERRUPTED, HelperStage.DROPPED, HelperStage.CANCELLED)) {
            val h = Harness(this, Agent(ignoreCancel = true))
            h.bridge.onDelegate(delegate(4))
            runCurrent()
            h.bridge.onEvent(DuplexEvent.Helper(DuplexTurn(4), stage))
            h.agent.reply("question 4", "late")
            runCurrent()
            assertEquals(emptyList(), h.sent, "$stage")
        }
    }

    @Test
    fun otherHelperStagesAndOtherTurnsDoNotCancel() = runTest {
        val h = Harness(this)
        h.bridge.onDelegate(delegate(4))
        runCurrent()
        h.bridge.onEvent(DuplexEvent.Helper(DuplexTurn(4), HelperStage.CHECKING))
        h.bridge.onEvent(DuplexEvent.Flush(PlaybackEpoch(1), DuplexTurn(9), 0.0, 1.0))
        h.agent.reply("question 4", "answer")
        runCurrent()
        assertEquals(1, h.sent.size)
    }

    @Test
    fun aDelegationForASupersededTurnIsNeverAsked() = runTest {
        val h = Harness(this)
        h.bridge.supersede(DuplexTurn(6))
        h.bridge.onDelegate(delegate(6))
        runCurrent()
        assertEquals(emptyList(), h.agent.asked)
    }

    @Test
    fun theCallEndingCancelsEveryDelegationAndNothingIsSentAfterIt() = runTest {
        val h = Harness(this, Agent(ignoreCancel = true))
        h.bridge.onDelegate(delegate(1))
        h.bridge.onDelegate(delegate(2))
        runCurrent()
        h.bridge.close()
        h.agent.reply("question 1", "late")
        h.agent.reply("question 2", "late")
        h.bridge.onDelegate(delegate(3))
        runCurrent()
        assertEquals(emptyList(), h.sent)
        assertTrue("question 3" !in h.agent.asked)
    }
}
