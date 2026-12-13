package com.letta.mobile.data.feed.client

import com.letta.mobile.data.controller.node.iroh.feed.Conv
import com.letta.mobile.data.controller.node.iroh.feed.RouterFeedHost
import com.letta.mobile.data.controller.node.iroh.feed.TurnName
import com.letta.mobile.data.controller.node.iroh.feed.writerFor
import com.letta.mobile.data.presence.ActiveTurnPhase
import com.letta.mobile.data.presence.ActiveTurnSession
import com.letta.mobile.data.presence.ActiveTurnTerminalKind
import com.letta.mobile.data.presence.identity
import com.letta.mobile.data.runtime.TurnFailureNotices
import com.letta.mobile.data.session.graph.bindSessionTurns
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.transport.api.ChannelTurnEventTap
import com.letta.mobile.runtime.RunId
import com.letta.mobile.ui.chat.session.FakeTimelineChatSession
import com.letta.mobile.ui.chat.session.TimelineChatRunControls
import com.letta.mobile.ui.chat.session.TimelineChatSessionOptions
import com.letta.mobile.ui.chat.session.TimelineChatSessionPort
import com.letta.mobile.ui.chat.session.TimelineChatTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A turn keeps running on the host after this client's stream is lost. Against one real host (journal, `feed.subscribe`
 * route, registry, push) the client reattaches, learns the running turn from the journal, shows Stop, and Stop sends the
 * abort for that exact run; the turn ends when the host's record closes it. The client keeps no lock, timer or poll.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReattachedTurnStopTest {
    private val conv = Conv.default
    private val turn = TurnName("cm-1")
    private val run = RunId("local-run-7")

    @Test
    fun aTurnTheHostKeepsRunningAfterTheStreamIsLostShowsStopOnReattachAndStopAbortsThatRun() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val journal = host.journal.writerFor(conv, turn)
        val aborts = mutableListOf<RunId>()
        // The App Server behind the host: it honours an abort of the running run by ending it as cancelled.
        val tap = ChannelTurnEventTap(logicalRun = { RunId(turn.value) }, abort = { agent, conversation, aborted ->
            assertEquals(conv.agent, agent)
            assertEquals(conv.conversation.value, conversation.value)
            aborts += aborted
            journal.append(stopReason(aborted, "cancelled"))
            journal.close(terminalObserved = true)
            true
        })
        val session = ActiveTurnSession(backgroundScope, now = { testScheduler.currentTime })
        val detach = bindSessionTurns(session, tap)
        val owner = session.owner(conv.conversation, conv.agent)
        val port = port(session, tap)
        val phone = host.device("phone")
        FeedTimelineSource(phone, conv.agent, conv.conversation, backgroundScope, turns = tap).start()

        // The turn starts on this client's own stream; its run is promoted from the placeholder once the host names it.
        tap.publish(started("iroh-run-1"))
        journal.append(text("Working", 1))
        tap.publish(started(run.value))
        settle()
        assertTrue(port.uiState.value.isStreaming)

        // The stream is lost: the session-loss cut-off's error, then its synthetic failed terminal.
        phone.cut()
        tap.publish(ServerFrame.Error(id = "e", ts = "", code = TurnFailureNotices.CONNECTION_LOST_KIND,
            conversationId = conv.conversation.value, turnId = TURN_ID, runId = run.value))
        tap.publish(ServerFrame.TurnDone(id = "d", ts = "", turnId = TURN_ID, runId = run.value, status = "failed"))
        settle()
        assertFalse(port.uiState.value.isStreaming, "nothing to stop while this client cannot reach the host")

        // The host keeps running the turn, and the client reattaches.
        journal.append(text("Working on it", 2))
        phone.restore()
        settle()
        assertTrue(port.uiState.value.isStreaming, "reattached mid-turn, Stop shows again")
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)

        port.actions.stopRun()
        settle()
        assertEquals(listOf(run), aborts, "Stop aborts exactly the run the host is running")
        assertFalse(port.uiState.value.isStreaming, "the turn ends when the host's record closes it")
        assertEquals(ActiveTurnTerminalKind.Cancelled, owner.outcome.value)
        detach()
        session.close()
    }

    @Test
    fun aClientThatNeverSawTheTurnStartShowsStopFromTheHostsRecordAlone() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val journal = host.journal.writerFor(conv, turn)
        val aborts = mutableListOf<RunId>()
        val tap = ChannelTurnEventTap(logicalRun = { RunId(turn.value) }, abort = { _, _, aborted ->
            aborts += aborted
            journal.append(stopReason(aborted, "cancelled"))
            journal.close(terminalObserved = true)
            true
        })
        val session = ActiveTurnSession(backgroundScope, now = { testScheduler.currentTime })
        val detach = bindSessionTurns(session, tap)
        val port = port(session, tap)
        journal.append(text("Started on another device", 1))

        FeedTimelineSource(host.device("tablet"), conv.agent, conv.conversation, backgroundScope, turns = tap).start()
        settle()
        assertTrue(port.uiState.value.isStreaming)

        port.actions.stopRun()
        settle()
        assertEquals(listOf(run), aborts)
        assertFalse(port.uiState.value.isStreaming)
        detach()
        session.close()
    }

    /**
     * The shared port bound to the session's owner. Its stop names the exact server run the session bound to the captured
     * turn, as the Android shell's abort hook does.
     */
    private fun TestScope.port(session: ActiveTurnSession, tap: ChannelTurnEventTap): TimelineChatSessionPort {
        val owner = session.owner(conv.conversation, conv.agent)
        val stop: suspend () -> Boolean = {
            owner.state.value.identity()?.let { captured ->
                session.serverRunId(conv.conversation, captured)?.let { server ->
                    tap.abortExact(conv.agent, com.letta.mobile.runtime.ConversationId(conv.conversation.value), RunId(server))
                }
            } ?: false
        }
        val port = TimelineChatSessionPort(
            FakeTimelineChatSession(),
            TimelineChatTarget(agentId = conv.agent.value, agentName = "Nora", conversationId = conv.conversation.value),
            backgroundScope,
            TimelineChatSessionOptions(controls = TimelineChatRunControls(stopRun = stop), activeTurnCoordinator = owner),
        )
        backgroundScope.launch { port.uiState.collect {} }
        return port
    }

    private fun started(runId: String) = ServerFrame.TurnStarted(id = "s-$runId", ts = "", agentId = conv.agent.value,
        conversationId = conv.conversation.value, turnId = TURN_ID, runId = runId)

    private fun text(content: String, seq: Int) = buildJsonObject {
        put("message_type", "assistant_message")
        put("id", "srv-lm-1")
        put("logical_message_id", "lm-1")
        put("turn_id", turn.value)
        put("run_id", run.value)
        put("content", content)
        put("text_seq", seq)
    }.toString()

    private fun stopReason(aborted: RunId, reason: String) = buildJsonObject {
        put("message_type", "stop_reason")
        put("stop_reason", reason)
        put("run_id", aborted.value)
        put("turn_id", turn.value)
    }.toString()

    private fun TestScope.settle() {
        advanceTimeBy(SETTLE_MS)
        runCurrent()
    }

    private companion object {
        const val TURN_ID = "turn-1"
        const val SETTLE_MS = 100L
    }
}
