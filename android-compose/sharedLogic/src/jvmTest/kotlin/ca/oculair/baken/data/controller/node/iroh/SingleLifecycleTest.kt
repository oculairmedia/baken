package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.CONVERSATION
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.envelope
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class SingleLifecycleTest {
    private fun status(turn: String, prompt: String? = null) = decode(envelope(EnvelopeType.LoopStatus) {
        put("loop_status", buildJsonObject {
            put("status", "PROCESSING_API_RESPONSE")
            put("turn_id", turn)
            prompt?.let {
                put("client_message_ids_by_run_id", buildJsonObject {
                    put("run", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(it)) })
                })
            }
        })
    })

    private fun end(turn: String?, input: String? = null) = decode(envelope(EnvelopeType.TurnFinished) {
        put("stop_reason", "end_turn")
        if (turn != null) put("turn_id", turn)
        input?.let { put("client_message_ids", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(it)))) }
    })

    private fun ServerStartedTurnViewer.states() = allFrames.map { raw ->
        val frame = Json.parseToJsonElement(raw).jsonObject
        val status = frame["loop_status"]?.jsonObject
        status?.text("turn_id") ?: status?.text("status") ?: frame.text("type")
    }

    @Test fun disconnectFencesLateFrameEvenBeforeAnotherGeneration() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T").copy(connectionGeneration = 4))
        testScheduler.runCurrent()
        node.host.lifecycle.disconnected()
        node.frames.emit(status("T").copy(connectionGeneration = 4))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "UNKNOWN"), viewer.states())
        node.frames.emit(status("V").copy(connectionGeneration = 5))
        testScheduler.runCurrent()
        assertEquals("V", viewer.states().last())
    }

    @Test fun failedSyncRetriesOnlyOnAnotherEvent() = runTest {
        val outcome = syncRetry({ error("transport failed") }) { testScheduler.runCurrent() }
        assertEquals(SyncRetry(1, "UNKNOWN", 1, "WAITING_ON_INPUT"), outcome)
    }

    @Test fun stalledSyncRetriesWithoutPublishingOldState() = runTest {
        val outcome = syncRetry({ kotlinx.coroutines.awaitCancellation() }) { testScheduler.advanceTimeBy(90_000) }
        assertEquals(SyncRetry(1, "UNKNOWN", 1, "WAITING_ON_INPUT"), outcome)
    }

    private data class SyncRetry(val asked: Int, val state: String?, val askedAgain: Int, val stateAfter: String?)

    private suspend fun kotlinx.coroutines.test.TestScope.syncRetry(
        attempt: suspend () -> Unit,
        awaitFailure: () -> Unit,
    ): SyncRetry {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.host.lifecycle.requestSync = { node.syncs++; attempt() }
        node.frames.emit(status("T"))
        node.frames.emit(end(null))
        awaitFailure()
        val asked = node.syncs
        val state = viewer.states().last()
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        return SyncRetry(asked, state, node.syncs, viewer.states().last())
    }

    @Test fun lastViewerLeavingDoesNotSuppressTheJournalsAnswer() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val viewers = mutableSetOf(viewer)
        val node = startedTurnNode { viewers.toSet() }
        node.snapshot = decode(ServerStartedTurnFixtures.idleLoopStatus())
        node.serveSync()
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("visible")))
        testScheduler.runCurrent()
        val answer = requireNotNull(node.host.lifecycle.requestSync)
        node.host.lifecycle.requestSync = { key -> viewers.clear(); answer(key) }
        node.frames.emit(end(null))
        testScheduler.runCurrent()
        assertEquals(1, node.syncs)
        assertEquals(listOf("T", "stream_delta", "UNKNOWN"), viewer.states())
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun attributedForeignEndOpensTheQueue() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE, MessageId("mine"))
        node.frames.emit(status("U"))
        node.frames.emit(idleFor("U"))
        node.frames.emit(end("U", "other"))
        node.frames.emit(status("V"))
        node.frames.emit(end("V", "mine"))
        testScheduler.runCurrent()
        assertEquals(listOf("U", "U", "turn_finished", "V"), viewer.states())
        release()
        testScheduler.runCurrent()
        assertEquals("turn_finished", viewer.states().last())
    }

    @Test fun foreignEndDoesNotEraseRunningLease() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        node.frames.emit(end("U"))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished"), viewer.states())
    }

    @Test fun matchingEndRestoresIdleAfterIdLessEnd() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        node.frames.emit(end(null))
        node.frames.emit(end("T"))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "UNKNOWN", "turn_finished", "WAITING_ON_INPUT"), viewer.states())
    }

    @Test fun foreignTerminalDuringSyncLeavesTheJournalOpen() = runTest {
        val node = startedTurnNode { emptySet() }
        node.frames.emit(status("T"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("visible")))
        testScheduler.runCurrent()
        node.host.lifecycle.requestSync = { kotlinx.coroutines.awaitCancellation() }
        node.host.lifecycle.refresh(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(end("U"))
        testScheduler.runCurrent()
        assertEquals("stream_delta", journalEntries(node.journal).last().kind)
    }

    @Test fun matchingTerminalDuringSyncEndsTheKnownLease() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        node.host.lifecycle.connect(controllerRunning { kotlinx.coroutines.flow.emptyFlow() })
        testScheduler.runCurrent()
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished"), viewer.states())
        node.frames.emit(status("U"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished", "U"), viewer.states())
    }

    @Test fun reconnectRejectsTheFailedGeneration() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T").copy(connectionGeneration = 4))
        testScheduler.runCurrent()
        node.host.lifecycle.disconnected()
        node.host.lifecycle.connect(controllerRunning { kotlinx.coroutines.flow.emptyFlow() })
        testScheduler.runCurrent()
        node.frames.emit(status("stale").copy(connectionGeneration = 4))
        node.frames.emit(status("U").copy(connectionGeneration = 5))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "UNKNOWN", "U"), viewer.states())
    }

    @Test fun lateHolderDoesNotBlockAnEarlierEnd() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val lifecycle = node.host.lifecycle
        val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
        val first = lifecycle.hold(key)
        node.frames.emit(status("S"))
        node.frames.emit(end("S"))
        node.frames.emit(status("T"))
        node.frames.emit(end("T"))
        node.frames.emit(status("U"))
        testScheduler.runCurrent()
        val second = lifecycle.hold(key, MessageId("mine"))
        first()
        testScheduler.runCurrent()
        assertEquals(listOf("S", "turn_finished", "T", "turn_finished", "U"), viewer.states())
        node.frames.emit(idleFor("U"))
        node.frames.emit(end("U", "mine"))
        testScheduler.runCurrent()
        assertEquals(2, viewer.states().count { it == "turn_finished" })
        second()
        testScheduler.runCurrent()
        assertEquals(listOf("U", "turn_finished"), viewer.states().takeLast(2))
    }

    @Test fun detachedRedialUsesObserverTimeout() = runTest {
        assertEquals(listOf("U", "peer"), clientTurnWrite(detach = true))
    }

    @Test fun liveInitiatorCanWritePastObserverTimeout() = runTest {
        assertEquals(listOf("U", "delivered"), clientTurnWrite(detach = false))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.clientTurnWrite(detach: Boolean): List<String> {
        val initiator = ServerStartedTurnViewer("peer")
        val healthy = ServerStartedTurnViewer("healthy")
        val journal = FeedJournalStore()
        val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
        val host = NodeTurnHost(backgroundScope, journal)
        val outcomes = mutableListOf<String>()
        val slow = object : ViewerHandle {
            override val connectionId = "peer"
            override suspend fun writeFrame(frame: String): Boolean {
                kotlinx.coroutines.delay(25)
                outcomes += "delivered"
                return true
            }
        }
        val fanout = ConversationTurnFanout(key.conversationId, key, TurnFanoutDelivery(viewersFor = { emptySet() }), initiator)
        val writer = journal.openTurn(ca.oculair.baken.data.model.AgentId(key.agentId), CONVERSATION, "mine")
        val turn = NodeTurn(key.conversationId, "mine", fanout, writer, initiatorEndpointId = "peer") {
            kotlinx.coroutines.awaitCancellation()
        }
        val caller = backgroundScope.launch { host.run(turn) }
        testScheduler.runCurrent()
        if (detach) caller.cancel()
        testScheduler.runCurrent()
        host.lifecycle.delivery = TurnFanoutDelivery(
            viewersFor = { setOf(healthy) },
            unregisterViewer = { _, viewer -> outcomes += viewer.connectionId },
            observerWriteTimeoutMs = 10,
        )
        host.lifecycle.register(CONVERSATION, slow) { true }
        host.lifecycle.apply(key, status("U"), host.lifecycle.delivery)
        testScheduler.runCurrent()
        outcomes.addAll(healthy.states().filterNotNull())
        testScheduler.advanceTimeBy(30)
        return outcomes
    }

    @Test fun stalledInitialReplayTimesOut() = runTest {
        val healthy = ServerStartedTurnViewer("healthy")
        var stopped = false
        val stalled = object : ViewerHandle {
            override val connectionId = "stalled"
            override suspend fun writeFrame(frame: String): Boolean = try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                stopped = true
            }
        }
        val lifecycle = HostLifecycle(backgroundScope, ObserverWriteQueue(backgroundScope))
        lifecycle.register(CONVERSATION, stalled) { true }
        lifecycle.register(CONVERSATION, healthy) { true }
        testScheduler.advanceTimeBy(60_000)
        assertEquals(true, stopped)
        assertEquals(listOf("UNKNOWN"), healthy.states())
    }

    @Test fun stalledLifecycleViewerIsDroppedWithoutBlockingAnotherViewer() = runTest {
        val healthy = ServerStartedTurnViewer("healthy")
        val stalled = object : ViewerHandle {
            override val connectionId = "stalled"
            override suspend fun writeFrame(frame: String): Boolean = kotlinx.coroutines.awaitCancellation()
        }
        val dropped = mutableListOf<ViewerHandle>()
        val delivery = TurnFanoutDelivery(
            viewersFor = { setOf(stalled, healthy) },
            unregisterViewer = { _, viewer -> dropped.add(viewer) },
            observerWriteTimeoutMs = 10,
        )
        val lifecycle = HostLifecycle(backgroundScope, ObserverWriteQueue(backgroundScope))
        lifecycle.apply(ServerStartedTurnFixtures.RUNTIME_SCOPE, status("T"), delivery)
        testScheduler.advanceTimeBy(11)
        assertEquals(listOf<ViewerHandle>(stalled), dropped.toList())
        assertEquals(listOf("T"), healthy.states())
    }

    @Test fun syncIdleStillAcceptsOnlyTheKnownEnd() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        node.host.lifecycle.requestSync = {}
        node.host.lifecycle.refresh(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(decode(envelope(EnvelopeType.LoopStatus) {
            put("loop_status", IDLE.getValue("loop_status"))
        }))
        node.frames.emit(end("U"))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "WAITING_ON_INPUT", "turn_finished"), viewer.states())
    }

    @Test fun syncIdleWaitsForTheEndOrAReplacement() = runTest {
        for (terminal in listOf(true, false)) {
            val node = startedTurnNode { emptySet() }
            node.frames.emit(status("T"))
            node.frames.emit(decode(ServerStartedTurnFixtures.assistant("text")))
            testScheduler.runCurrent()
            node.host.lifecycle.requestSync = {}
            node.host.lifecycle.refresh(ServerStartedTurnFixtures.RUNTIME_SCOPE)
            node.frames.emit(decode(ServerStartedTurnFixtures.idleLoopStatus()))
            testScheduler.runCurrent()
            assertEquals("stream_delta", journalEntries(node.journal).last().kind)
            node.frames.emit(if (terminal) end("T") else status("U"))
            testScheduler.runCurrent()
            assertEquals(terminal.toString(), journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
        }
    }

    @Test fun staleSyncTimeoutCannotOverwriteFinishedIdle() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        node.host.lifecycle.requestSync = { kotlinx.coroutines.awaitCancellation() }
        node.host.lifecycle.refresh(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        testScheduler.runCurrent()
        node.frames.emit(end("T"))
        testScheduler.advanceTimeBy(30_001)
        assertEquals(listOf("T", "turn_finished"), viewer.states())
    }

    @Test fun aNewCollectorDoesNotHoldItsPredecessorsEnd() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("old text")))
        testScheduler.runCurrent()
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(decode(ServerStartedTurnFixtures.idleLoopStatus()))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "stream_delta", "WAITING_ON_INPUT", "turn_finished"), viewer.states())
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
        node.frames.emit(status("U"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("new text")))
        node.frames.emit(end("U"))
        testScheduler.runCurrent()
        assertEquals(listOf("U", "stream_delta"), viewer.states().takeLast(2))
        release()
        testScheduler.runCurrent()
        assertEquals(listOf("U", "stream_delta", "turn_finished"), viewer.states().takeLast(3))
    }

    @Test fun idleBetweenTurnsDoesNotHideTheNewRunningTurn() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val runtime = ServerStartedTurnFixtures.RUNTIME_SCOPE
        node.frames.emit(status("T"))
        node.frames.emit(idleFor("T"))
        testScheduler.runCurrent()
        val protocol = IrohRelayedTurnProtocol(
            runtime, null, ConversationTurnFanout(runtime.conversationId, runtime, TurnFanoutDelivery(viewersFor = { emptySet() }), null),
            writeControl = {},
        ).onHost(node.host)
        val running = controllerRunning {
            kotlinx.coroutines.flow.flow {
                node.frames.emit(end("T"))
                node.frames.emit(idleFor(null))
                node.frames.emit(status("U"))
                testScheduler.runCurrent()
                assertEquals(listOf("T", "T", "turn_finished", "WAITING_ON_INPUT", "U"), viewer.states())
                node.frames.emit(decode(ServerStartedTurnFixtures.assistant("first")))
                node.frames.emit(idleFor(null))
                node.frames.emit(end("U"))
                testScheduler.runCurrent()
                assertEquals("stream_delta", viewer.states().last())
            }
        }
        relayTurn(running, turnCommandFor(runtime, "input-U"), protocol) { throw it }
        testScheduler.runCurrent()
        assertEquals(listOf("stream_delta", "WAITING_ON_INPUT", "turn_finished"), viewer.states().takeLast(3))
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    private fun idleFor(turn: String?) = decode(envelope(EnvelopeType.LoopStatus) {
        put("loop_status", buildJsonObject {
            put("status", "WAITING_ON_INPUT")
            turn?.let { put("turn_id", it) }
        })
    })

    @Test fun successorEndWaitsForItsOwnCollector() = runTest { assertEquals(2, queuedSuccessor(false)) }

    @Test fun successorIdleWaitsForItsOwnCollector() = runTest { assertEquals(2, queuedSuccessor(true)) }

    private suspend fun kotlinx.coroutines.test.TestScope.queuedSuccessor(withIdle: Boolean): Int {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode(sharedWrites = true) { setOf(viewer) }
        val lifecycle = node.host.lifecycle
        val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
        val releaseT = lifecycle.hold(key)
        node.frames.emit(status("T"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("old")))
        testScheduler.runCurrent()
        val releaseU = lifecycle.hold(key, MessageId("input-U"))
        node.frames.emit(end("T"))
        node.frames.emit(status("U", "input-U"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("new")))
        if (withIdle) node.frames.emit(idleFor("U"))
        node.frames.emit(end("U"))
        testScheduler.runCurrent()
        releaseT()
        testScheduler.runCurrent()
        assertEquals(listOf("T", "stream_delta", "turn_finished", "U", "stream_delta"), viewer.states())
        assertEquals(1, journalEntries(node.journal).count { it.kind == "turn_closed" })
        releaseU()
        testScheduler.runCurrent()
        val suffix = if (withIdle) listOf("U", "turn_finished") else listOf("stream_delta", "turn_finished")
        assertEquals(suffix, viewer.states().takeLast(2))
        assertEquals(listOf("true", "true"), journalEntries(node.journal).filter { it.kind == "turn_closed" }
            .map { it.payload?.get("terminal_observed").toString() })
        return viewer.states().count { it == "turn_finished" }
    }

    @Test fun eachCollectorUsesItsOwnPredecessor() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        val endFirst = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(end("T"))
        node.frames.emit(status("U"))
        testScheduler.runCurrent()
        val endSecond = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(end("U"))
        node.frames.emit(status("V"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished", "U"), viewer.states())
        endFirst()
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished", "U", "turn_finished", "V"), viewer.states())
        endSecond()
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished", "U", "turn_finished", "V"), viewer.states())
    }

    @Test fun aStatusNamingTheNewInputMakesThePredecessorOwned() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE, MessageId("input"))
        node.frames.emit(status("T", "input"))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "T"), viewer.states())
        release()
        testScheduler.runCurrent()
        assertEquals(listOf("T", "T", "turn_finished"), viewer.states())
    }

    @Test fun followingStatusWaitsForHeldTerminalAndClosesItsJournal() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("visible")))
        node.frames.emit(end("T"))
        node.frames.emit(status("U"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "stream_delta"), viewer.states())
        release()
        testScheduler.runCurrent()
        assertEquals(listOf("T", "stream_delta", "turn_finished", "U"), viewer.states())
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun disconnectDrainsTheNextReplyBeforeUnknown() = runTest {
        assertEquals(DRAINED, drainBeforeReset(newGeneration = false))
    }

    @Test fun newerGenerationDrainsTheNextReplyBeforeUnknown() = runTest {
        assertEquals(DRAINED, drainBeforeReset(newGeneration = true))
    }

    private data class Drained(val kinds: List<String>, val nextReply: List<String?>, val nextTurns: Int, val state: String?)

    private suspend fun kotlinx.coroutines.test.TestScope.drainBeforeReset(newGeneration: Boolean): Drained {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(status("T").copy(connectionGeneration = 1))
        testScheduler.runCurrent()
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("first")))
        node.frames.emit(end("T"))
        node.frames.emit(status("U"))
        // Separate message kinds: adjacent assistant chunks coalesce into one feed row.
        val prompt = ServerStartedTurnFixtures.delta(mapOf("message_type" to "user_message", "content" to "second", "id" to "u"))
        node.frames.emit(decode(ServerStartedTurnFixtures.frame(prompt)))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("third")))
        testScheduler.runCurrent()
        if (newGeneration) {
            val other = ServerStartedTurnFixtures.RUNTIME_SCOPE.copy(conversationId = "other")
            node.host.lifecycle.apply(other, status("V").copy(connectionGeneration = 2), TurnFanoutDelivery(viewersFor = { emptySet() }))
        } else node.host.lifecycle.disconnected()
        release()
        testScheduler.runCurrent()
        val entries = journalEntries(node.journal)
        return Drained(
            kinds = entries.map { it.kind },
            nextReply = entries.takeLast(2).map { it.payload?.text("content") },
            nextTurns = entries.takeLast(3).map { it.turn }.distinct().size,
            state = viewer.states().last { it != "stream_delta" && it != "V" },
        )
    }

    @Test fun limitOpensTheLaneOnceInOrder() = runTest {
        val recorder = ca.oculair.baken.util.TelemetryRecorder()
        ca.oculair.baken.util.Telemetry.installRecorder(recorder).use {
            val node = startedTurnNode { emptySet() }
            val lifecycle = node.host.lifecycle
            val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
            val target = TurnFanoutDelivery(viewersFor = { emptySet() })
            val release = lifecycle.hold(key)
            lifecycle.apply(key, status("T"), target)
            val seen = mutableListOf<Int>()
            lifecycle.apply(key, end("T"), target) { seen += 0 }
            for (index in 1..130) lifecycle.apply(key, status("U"), target) { seen += index }
            assertEquals((0..130).toList(), seen)
            release()
            assertEquals(131, seen.size)
            val warning = recorder.snapshot().single { it.name == "turn.hold_limit" }
            assertEquals("128", warning.attrs["count"].toString())
        }
    }

    @Test fun stoppedCollectorReportsRejectedJournalWork() = runTest {
        val recorder = ca.oculair.baken.util.TelemetryRecorder()
        ca.oculair.baken.util.Telemetry.installRecorder(recorder).use {
            val node = startedTurnNode { emptySet() }
            val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
            node.frames.emit(status("T"))
            node.frames.emit(end("T"))
            testScheduler.runCurrent()
            node.host.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            testScheduler.runCurrent()
            release()
            assertEquals(1, recorder.snapshot().count { it.name == "turn.journal_relay_closed" })
        }
    }

    @Test fun nextDeltaCannotEnterTheHeldTurnsJournal() = runTest {
        val node = startedTurnNode { emptySet() }
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(status("T"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("one")))
        node.frames.emit(end("T"))
        node.frames.emit(status("U"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("two")))
        testScheduler.runCurrent()
        release()
        testScheduler.runCurrent()
        val entries = journalEntries(node.journal)
        assertEquals(listOf("turn_open", "stream_delta", "turn_closed", "turn_open", "stream_delta"), entries.map { it.kind })
        assertEquals("true", entries[2].payload?.get("terminal_observed").toString())
    }

    @Test fun releaseDoesNotRunJournalCodeOnTheCaller() = runTest {
        val node = startedTurnNode { emptySet() }
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(status("T"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("one")))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        release()
        assertEquals("stream_delta", journalEntries(node.journal).last().kind)
        node.nowMs += SERVER_TURN_SILENCE_MS
        testScheduler.advanceTimeBy(SILENCE_CHECK_MS + 1)
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun shutdownCannotRunTheReleaseCallbackTwice() = runTest {
        val node = startedTurnNode { emptySet() }
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(status("T"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("one")))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        node.host.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        release()
        testScheduler.runCurrent()
        assertEquals(1, journalEntries(node.journal).count { it.kind == "turn_closed" })
    }

    @Test fun releaseIsOncePerCollector() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val first = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        val second = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(status("T"))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        first()
        first()
        testScheduler.runCurrent()
        assertEquals(listOf("T"), viewer.states())
        second()
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished"), viewer.states())
    }

    @Test fun heldTerminalCommitsToTheJournal() = runTest {
        val node = startedTurnNode { emptySet() }
        val release = node.host.lifecycle.hold(ServerStartedTurnFixtures.RUNTIME_SCOPE)
        node.frames.emit(status("T"))
        node.frames.emit(decode(ServerStartedTurnFixtures.assistant("visible")))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        release()
        testScheduler.runCurrent()
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun reconnectIsBoundedAndOnlyRefreshesFollowedScopes() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { emptySet() }
        val followed = (1..10).map { "c$it" }.toSet()
        val delivery = TurnFanoutDelivery(viewersFor = { if (it in followed) setOf(viewer) else emptySet() })
        val lifecycle = node.host.lifecycle
        val first = ServerStartedTurnFixtures.RUNTIME_SCOPE
        for (i in 1..100) {
            lifecycle.apply(first.copy(conversationId = "c$i"), status("T$i").copy(connectionGeneration = 1), delivery)
        }
        val calls = mutableListOf<String>()
        lifecycle.requestSync = { calls += it.conversationId; kotlinx.coroutines.awaitCancellation() }
        lifecycle.apply(first, status("U").copy(connectionGeneration = 2), delivery)
        testScheduler.runCurrent()
        assertEquals(4, calls.size)
        assertEquals(true, followed.containsAll(calls))
        lifecycle.disconnected()
        testScheduler.advanceTimeBy(90_000)
        assertEquals(4, calls.size)
    }

    @Test fun joinAfterFinishSeesIdle() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "turn_finished"), viewer.states())
        val late = ServerStartedTurnViewer("late")
        node.host.replayLoopStatus(CONVERSATION, late)
        testScheduler.runCurrent()
        assertEquals(listOf("WAITING_ON_INPUT"), late.states())
    }

    @Test fun onlyAnonymousEndShowsUnknown() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        for (id in listOf("U", null)) {
            node.frames.emit(status("T"))
            node.frames.emit(end(id))
            testScheduler.runCurrent()
            assertEquals(if (id == null) "UNKNOWN" else "T", viewer.states().last())
        }
    }

    @Test fun generationChangeFencesPriorFramesForBothViewers() = runTest {
        val viewers = setOf(ServerStartedTurnViewer("one"), ServerStartedTurnViewer("two"))
        val node = startedTurnNode { viewers }
        node.frames.emit(status("T").copy(connectionGeneration = 1))
        node.frames.emit(status("V").copy(connectionGeneration = 2))
        node.frames.emit(status("T").copy(connectionGeneration = 1))
        testScheduler.runCurrent()
        viewers.forEach { assertEquals(listOf("T", "UNKNOWN", "V"), it.states()) }
    }

    private companion object {
        val DRAINED = Drained(
            kinds = listOf("turn_open", "stream_delta", "turn_closed", "turn_open", "stream_delta", "stream_delta"),
            nextReply = listOf("second", "third"),
            nextTurns = 1,
            state = "UNKNOWN",
        )
    }
}
