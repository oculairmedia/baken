package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.presence.ActiveTurnSession
import ca.oculair.baken.data.presence.ActiveTurnTerminalKind
import ca.oculair.baken.data.presence.identity
import ca.oculair.baken.data.session.graph.abortSessionTurn
import ca.oculair.baken.data.session.graph.bindSessionTurns
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.ChannelTurnEventTap
import ca.oculair.baken.data.transport.api.HostTurnRecord
import ca.oculair.baken.data.transport.api.HostTurnState
import ca.oculair.baken.data.transport.api.ReplayedHostTurns
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.RunId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class IrohObserverReattachTest : IrohObserverFixture() {
    private val agent = AgentId("agent-1")
    private val conversation = ConversationId("conv-1")
    private val viewerScope = AppServerRuntimeScope(agent.value, conversation.value)
    private val aborts = mutableListOf<Triple<String, String, String>>()
    private val reports = mutableListOf<HostTurnRecord>()
    private val tap = ChannelTurnEventTap(logicalRun = { error("no local turn") }, abort = { owner, chat, run ->
        aborts += Triple(owner.value, chat.value, run.value)
        true
    })
    private val replay = ReplayedHostTurns { records ->
        reports.addAll(records)
        tap.reportHostTurns(records)
    }
    private val registry = IrohTurnRegistry()
    private val stream = MutableSharedFlow<AppServerReceivedFrame>()
    private val connection = IrohConnectionSession(
        scope = testScope.backgroundScope,
        ingestObserverFrame = { receive(it) },
        resubscribe = { error("no prior view") },
        replayedTurns = replay,
    )
    private val emitted = mutableListOf<ServerFrame>()
    private var beforeProjection: () -> Unit = {}
    private val observer = IrohObserverIngestor(
        scope = testScope.backgroundScope,
        turnRegistry = registry,
        connectionGeneration = connection::currentGeneration,
        emitBoth = { emitted.add(it); tap.publish(it) },
        adminRpc = { _, _, _ -> error("unexpected") },
        recordFrameOwnership = { _, _ -> beforeProjection() },
    ).also {
        it.replayedTurns = replay
        it.onDraft = tap::publishDraft
    }

    @Test
    fun attachingAndReconnectingRestoreStopForOnlyTheExactHostRun() = testScope.runTest {
        val session = ActiveTurnSession(backgroundScope, now = { testScheduler.currentTime })
        val detach = bindSessionTurns(session, tap)
        val owner = session.owner(conversation, agent)
        ready()
        runCurrent()
        val original = connection.currentGeneration()
        stream.emit(running())
        runCurrent()
        val turn = assertNotNull(owner.state.value.identity())
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        assertEquals(RunId("prompt"), reports.single().logicalRunId)
        connection.onNotReady()
        assertFalse(abortSessionTurn(session, tap, agent, conversation, turn))

        ready()
        runCurrent()
        stream.emit(running())
        stream.emit(running())
        runCurrent()
        stream.emit(running(run = "stale-run").copy(connectionGeneration = original))
        stream.emit(idle().copy(connectionGeneration = original))
        runCurrent()
        receive(finished("old-run"))
        receive(turnFinishedFrame(TerminalFrameSpec(agent.value, conversation.value, 3L, "old-prompt", "local-run-55")))
        assertEquals(turn, owner.state.value.identity())
        assertTrue(abortSessionTurn(session, tap, agent, conversation, turn))
        assertEquals(listOf(Triple(agent.value, conversation.value, "local-run-55")), aborts)

        receive(finished("local-run-55"))
        assertFalse(abortSessionTurn(session, tap, agent, conversation, turn))
        assertEquals(ActiveTurnTerminalKind.Finished, owner.outcome.value)
        assertEquals(
            listOf(HostTurnState.Open, HostTurnState.Unobserved, HostTurnState.Open, HostTurnState.Finished),
            reports.map { it.state },
        )
        connection.stopAndJoin()
        detach()
        session.close()
    }

    @Test
    fun supersededRunsAndOtherScopesCannotRedirectOrEndStop() = testScope.runTest {
        val session = ActiveTurnSession(backgroundScope, now = { testScheduler.currentTime })
        val detach = bindSessionTurns(session, tap)
        val owner = session.owner(conversation, agent)
        ready()
        runCurrent()
        stream.emit(running())
        stream.emit(running(run = "next-run"))
        stream.emit(running())
        stream.emit(finished("local-run-55"))
        stream.emit(running(run = "wrong-agent-run", scope = viewerScope.copy(agentId = "other-agent")))
        stream.emit(loopStatusFrame(LoopFrameSpec("other-agent", conversation.value, 5L, "WAITING_ON_INPUT")))
        stream.emit(turnFinishedFrame(TerminalFrameSpec(agent.value, "other-chat", 6L, "prompt", "next-run")))
        runCurrent()

        assertEquals(listOf("local-run-55", "next-run"), reports.map { it.serverRunId.value })
        val turn = assertNotNull(owner.state.value.identity())
        assertTrue(abortSessionTurn(session, tap, agent, conversation, turn))
        assertEquals(listOf(Triple(agent.value, conversation.value, "next-run")), aborts)
        stream.emit(finished("next-run"))
        runCurrent()
        assertEquals(HostTurnState.Finished, reports.last().state)
        connection.stopAndJoin()
        detach()
        session.close()
    }

    @Test
    fun aDisconnectDuringIngestionFencesThePendingDraft() = testScope.runTest {
        ready()
        receive(running())
        val published = mutableListOf<RunId>()
        val detach = tap.observeTurns { _, logical, _ -> published.add(logical) }
        beforeProjection = connection::onNotReady
        receive(stop("cancelled"))
        assertEquals(HostTurnState.Unobserved, reports.last().state)
        assertTrue(published.isEmpty())
        connection.stopAndJoin()
        detach()
    }

    @Test
    fun anApprovalOnThePreviousConnectionCannotSwallowFinalIdleAfterReattach() = testScope.runTest {
        ready()
        runCurrent()
        stream.emit(running())
        stream.emit(stop("requires_approval"))
        stream.emit(idle())
        runCurrent()
        assertEquals(HostTurnState.Open, reports.single().state)
        connection.onNotReady()
        ready()
        runCurrent()
        stream.emit(running().copy(connectionGeneration = connection.currentGeneration()))
        stream.emit(idle())
        runCurrent()
        assertEquals(
            listOf(HostTurnState.Open, HostTurnState.Unobserved, HostTurnState.Open, HostTurnState.Finished),
            reports.map { it.state },
        )
        connection.stopAndJoin()
    }

    @Test
    fun onlyAnExactCurrentPassiveReplayWithoutALiveFeedCanReportARun() = testScope.runTest {
        ready(setOf(ConversationFeedWire.CAPABILITY, ConversationFeedWire.PUSH_CAPABILITY))
        receive(running())
        assertTrue(reports.isEmpty())
        ready(setOf(ConversationFeedWire.CAPABILITY))
        receive(running().copy(connectionGeneration = connection.currentGeneration() - 1))
        receive(running(ids = "[]"))
        receive(running(ids = """["prompt","other"]"""))
        receive(running(ids = """[" "]"""))
        receive(running(runs = """["local-run-55","another"]"""))
        receive(running(scope = viewerScope.copy(conversationId = "default")))
        receive(running(run = "iroh-run-placeholder"))
        receive(running(run = "iroh-observer-run-placeholder"))
        assertTrue(reports.isEmpty())
        receive(running())
        assertEquals(HostTurnState.Open, reports.single().state)
        connection.stopAndJoin()
    }

    @Test
    fun anEngineOwnedOrRetiredRunCannotBeReattachedByTheObserver() = testScope.runTest {
        ready()
        val local = engineOwnedTurn(registry)
        receive(running())
        val end = IrohTerminalPublication(local, IrohTerminalStatus("completed"), IrohTerminalSource.Engine)
        assertTrue(registry.claimTerminal(end))
        assertTrue(registry.retireClaimed(end))
        receive(running())
        assertTrue(reports.isEmpty())
        connection.stopAndJoin()
    }

    @Test
    fun idleDuringApprovalDoesNotEndTheTurnButAnExactCancellationDoes() = testScope.runTest {
        ready()
        receive(running())
        receive(stop("requires_approval"))
        receive(running())
        receive(idle())
        assertEquals(HostTurnState.Open, reports.single().state)
        receive(stop("cancelled"))
        receive(idle())
        receive(running())
        assertEquals(listOf(HostTurnState.Open, HostTurnState.Cancelled), reports.map { it.state })
        connection.stopAndJoin()
    }

    @Test
    fun finalIdleAloneClosesTheReplayedTurn() = testScope.runTest {
        ready()
        receive(running())
        receive(idle())
        receive(finished("local-run-55"))
        assertEquals(listOf(HostTurnState.Open, HostTurnState.Finished), reports.map { it.state })
        connection.stopAndJoin()
    }

    @Test
    fun unknownReleasesReplayWithoutBlockingTheNextPrompt() = testScope.runTest {
        ready()
        receive(running())
        receive(loopStatusFrame(LoopFrameSpec(agent.value, conversation.value, 3L, "UNKNOWN")))
        receive(running(run = "new-run", ids = """["next-prompt"]"""))
        assertEquals(listOf(HostTurnState.Open, HostTurnState.Unobserved, HostTurnState.Open), reports.map { it.state })
        connection.stopAndJoin()
    }

    @Test
    fun unknownKeepsOnlyAnExactTerminalMatch() = testScope.runTest {
        ready()
        receive(running())
        receive(loopStatusFrame(LoopFrameSpec(agent.value, conversation.value, 3L, "UNKNOWN")))
        receive(idle())
        receive(finished("foreign-run"))
        assertTrue(emitted.none { it is ServerFrame.TurnDone })
        receive(finished("local-run-55"))
        assertEquals(1, emitted.filterIsInstance<ServerFrame.TurnDone>().size)
        connection.stopAndJoin()
    }

    @Test
    fun unstampedTextDoesNotEraseTheUncertainTerminal() = testScope.runTest {
        ready()
        receive(running())
        receive(loopStatusFrame(LoopFrameSpec(agent.value, conversation.value, 3L, "UNKNOWN")))
        receive(streamDelta(agent.value, conversation.value, 4L, """{"message_type":"assistant_message","content":"text"}"""))
        receive(idle())
        assertTrue(emitted.none { it is ServerFrame.TurnDone })
        receive(finished("local-run-55"))
        val done = emitted.filterIsInstance<ServerFrame.TurnDone>().single()
        assertEquals("prompt" to "local-run-55", done.turnId to done.runId)
        connection.stopAndJoin()
    }

    private fun ready(features: Set<String> = emptySet()) {
        connection.onReady(IrohConnectionHandle(
            config = IrohConnectConfig("iroh://ticket", "", "device", "test"),
            ticket = "ticket", sessionId = "session", serverCapabilities = features, observerStreamFrames = stream,
            close = {},
        ))
    }

    private suspend fun receive(frame: AppServerReceivedFrame) {
        observer.ingestObserverFrame(ObserverFrameRequest(frame))
    }

    private fun running(
        run: String = "local-run-55",
        runs: String = """["$run"]""",
        ids: String = """["prompt"]""",
        scope: AppServerRuntimeScope = viewerScope,
    ): AppServerReceivedFrame = AppServerProtocol.decodeFrame(
        """
        {
          "type":"update_loop_status","runtime":{"agent_id":"${scope.agentId}","conversation_id":"${scope.conversationId}"},
          "event_seq":1,"emitted_at":"2026-07-09T00:00:01Z","idempotency_key":"viewer-1",
          "loop_status":{"status":"PROCESSING_API_RESPONSE","active_run_ids":$runs,
            "client_message_ids_by_run_id":{"$run":$ids}}
        }
        """.trimIndent(),
        AppServerChannel.Stream,
    )

    private fun idle() = loopStatusFrame(LoopFrameSpec(agent.value, conversation.value, 3L, "WAITING_ON_INPUT"))

    private fun finished(run: String) = turnFinishedFrame(TerminalFrameSpec(agent.value, conversation.value, 4L, run, run))

    private fun stop(reason: String) = streamDelta(
        agent.value, conversation.value, 2L,
        """{"message_type":"stop_reason","stop_reason":"$reason","run_id":"local-run-55"}""",
    )
}
