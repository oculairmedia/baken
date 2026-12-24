package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.presence.ActiveTurnRuntimeEvent
import ca.oculair.baken.data.presence.ActiveTurnSession
import ca.oculair.baken.data.presence.ActiveTurnTerminalKind
import ca.oculair.baken.data.runtime.TurnFailureNotices
import ca.oculair.baken.data.session.graph.bindSessionTurns
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.runtime.RunId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ChannelTurnEventTapTest {
    @Test
    fun replayUsesLatestRunEvenWhenTheFirstReporterUpdates() {
        val run = RunId("run")
        val first = kotlinx.coroutines.Job()
        val second = kotlinx.coroutines.Job()
        val tap = ChannelTurnEventTap({ run }, { _, _, _ -> false })
        val open = HostTurnRecord(AgentId("agent"), ConversationId("chat"), run, run, HostTurnState.Open)
        val latest = open.copy(serverRunId = RunId("latest"))
        tap.reportOwnedTurns(first, listOf(open))
        tap.reportOwnedTurns(second, listOf(open))
        tap.reportOwnedTurns(first, listOf(latest))
        val replay = mutableListOf<HostTurnRecord>()
        tap.observeHostTurns { replay += it }.invoke()
        tap.retireOwnedTurns(first)
        tap.observeHostTurns { replay += it }.invoke()
        assertEquals(listOf(latest, latest), replay)
    }

    @Test
    fun failedReplayDoesNotLeaveTheObserverRegistered() {
        val run = RunId("run")
        val tap = ChannelTurnEventTap({ run }, { _, _, _ -> false })
        val open = HostTurnRecord(AgentId("agent"), ConversationId("chat"), run, run, HostTurnState.Open)
        tap.reportHostTurns(listOf(open))
        var deliveries = 0
        kotlin.test.assertFailsWith<IllegalStateException> {
            tap.observeHostTurns { deliveries++; error("replay failed") }
        }
        tap.reportHostTurns(listOf(open.copy(state = HostTurnState.Unobserved)))
        assertEquals(1, deliveries)
    }

    @Test
    fun throwingObserverDoesNotBlockQueuedClose() {
        val run = RunId("run")
        val open = HostTurnRecord(AgentId("agent"), ConversationId("chat"), run, run, HostTurnState.Open)
        val close = open.copy(state = HostTurnState.Unobserved)
        val tap = ChannelTurnEventTap({ run }, { _, _, _ -> false })
        val failure = IllegalStateException("observer failed")
        val received = mutableListOf<HostTurnRecord>()
        tap.observeHostTurns {
            if (it == open) {
                tap.reportHostTurns(listOf(close))
                throw failure
            }
        }
        tap.observeHostTurns { received += it }
        kotlin.test.assertSame(failure, kotlin.test.assertFailsWith<IllegalStateException> { tap.reportHostTurns(listOf(open)) })
        assertEquals(listOf(open, close), received)
    }

    @Test
    fun recoveryNeedsAConnectionAndStopsOnlyWithAWorkingPushPath() = runTest {
        val channel = object : NoOpChannelTransport() {
            override val state = MutableStateFlow<ChannelTransportState>(ChannelTransportState.Idle)
            override var hostCapabilities: Set<String> = emptySet()
            override var activeTurnEvents: RuntimeTurnEventSource? = null
        }
        val recovery = channel.legacyRunRecovery()
        assertEquals(false, recovery.first())
        channel.state.value = ChannelTransportState.Connected("host", "session", null)
        channel.hostCapabilities = setOf(ConversationFeedWire.CAPABILITY, ConversationFeedWire.PUSH_CAPABILITY)
        assertEquals(true, recovery.first())
        channel.activeTurnEvents = ChannelTurnEventTap(logicalRun = { RunId(it.turnId) }, abort = { _, _, _ -> false })
        assertEquals(false, recovery.first())
        channel.hostCapabilities = setOf(ConversationFeedWire.CAPABILITY)
        assertEquals(true, recovery.first())
    }

    @Test
    fun terminalDuringGraphHandoffIsFencedBeforeRestoredStart() = runTest {
        val old = ActiveTurnSession(backgroundScope)
        val next = ActiveTurnSession(backgroundScope)
        val tap = ChannelTurnEventTap(logicalRun = { RunId(it.turnId) }, abort = { _, _, _ -> error("No action replay") })
        fun attach(session: ActiveTurnSession) = tap.observeTurns { draft, logical, server ->
            session.onEvent(ActiveTurnRuntimeEvent(ConversationId(checkNotNull(draft.conversationId).value),
                checkNotNull(draft.agentId), draft.payload, logical, server))
        }
        val detachOld = attach(old)
        val start = ServerFrame.TurnStarted(id = "start", ts = "", agentId = "agent", conversationId = "conversation",
            turnId = "turn", runId = "server")
        tap.publish(start)
        val detachNext = attach(next) // Providers construct the next graph before closing the previous graph.
        old.close()
        detachOld()
        tap.publish(ServerFrame.TurnDone(id = "done", ts = "", turnId = "turn", runId = "server", status = "completed"))
        tap.publish(start)
        assertEquals(ActiveTurnPhase.Idle, next.owner(ConversationId("conversation"), AgentId("agent")).state.value.phase)
        detachNext()
        next.close()
    }

    @Test
    fun terminalBeforePresentationFanoutAndLateOldFramesCannotLeaveBusy() = runTest {
        val session = ActiveTurnSession(backgroundScope)
        val tap = ChannelTurnEventTap(logicalRun = { RunId(it.turnId) }, abort = { _, _, _ ->
            error("Observation and restoration must not dispatch abort")
        })
        val detach = tap.observeTurns { draft, logical, server ->
            session.onEvent(ActiveTurnRuntimeEvent(ConversationId(checkNotNull(draft.conversationId).value),
                checkNotNull(draft.agentId), draft.payload, logical, server))
        }
        val owner = session.owner(ConversationId("conversation"), AgentId("agent"))
        tap.publish(ServerFrame.TurnStarted(id = "start", ts = "", agentId = "agent", conversationId = "conversation",
            turnId = "turn-one", runId = "server-one"))
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        // The terminal is consumed before the presentation fan-out; no UI frame collector is attached.
        tap.publish(ServerFrame.TurnDone(id = "done", ts = "", turnId = "turn-one", runId = "server-one", status = "completed"))
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase)
        tap.publish(ServerFrame.TurnStarted(id = "next", ts = "", agentId = "agent", conversationId = "conversation",
            turnId = "turn-two", runId = "server-two"))
        tap.publish(ServerFrame.TurnDone(id = "late", ts = "", turnId = "turn-one", runId = "server-one", status = "completed"))
        assertEquals("turn-two", owner.state.value.runId)
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        detach()
        session.close()
    }

    @Test
    fun onlyAConnectionLostFailureDetachesTheTurnEveryOtherFailureEndsIt() = runTest {
        val session = ActiveTurnSession(backgroundScope)
        val tap = ChannelTurnEventTap(logicalRun = { RunId(it.turnId) }, abort = { _, _, _ -> error("No stop pressed") })
        val detach = bindSessionTurns(session, tap)
        val owner = session.owner(ConversationId("conversation"), AgentId("agent"))
        fun start(turn: String) = tap.publish(ServerFrame.TurnStarted(id = "s-$turn", ts = "", agentId = "agent",
            conversationId = "conversation", turnId = turn, runId = "server-$turn"))
        fun failed(turn: String) = tap.publish(ServerFrame.TurnDone(id = "d-$turn", ts = "", turnId = turn,
            runId = "server-$turn", status = "failed"))

        start("one")
        tap.publish(ServerFrame.Error(id = "e", ts = "", code = TurnFailureNotices.CONNECTION_LOST_KIND,
            conversationId = "conversation", turnId = "one", runId = "server-one"))
        failed("one")
        assertEquals(ActiveTurnPhase.Idle, owner.state.value.phase)
        assertEquals(ActiveTurnTerminalKind.Detached, owner.outcome.value, "the host still runs a turn whose stream was lost")

        start("two")
        failed("two")
        assertEquals(ActiveTurnTerminalKind.Failed, owner.outcome.value, "a failure without a lost stream ends the turn")
        detach()
        session.close()
    }
}
