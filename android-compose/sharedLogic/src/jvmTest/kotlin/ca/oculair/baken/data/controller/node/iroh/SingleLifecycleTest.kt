package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.CONVERSATION
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.envelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class SingleLifecycleTest {
    private fun status(turn: String) = decode(envelope(EnvelopeType.LoopStatus) {
        put("loop_status", buildJsonObject {
            put("status", "PROCESSING_API_RESPONSE")
            put("turn_id", turn)
        })
    })

    private fun end(turn: String?) = decode(envelope(EnvelopeType.TurnFinished) {
        put("stop_reason", "end_turn")
        if (turn != null) put("turn_id", turn)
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
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.host.lifecycle.requestSync = { node.syncs++; error("transport failed") }
        node.frames.emit(status("T"))
        node.frames.emit(end(null))
        testScheduler.runCurrent()
        assertEquals(1, node.syncs)
        assertEquals("UNKNOWN", viewer.states().last())
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(2, node.syncs)
        assertEquals("UNKNOWN", viewer.states().last())
    }

    @Test fun stalledSyncRetriesWithoutPublishingOldState() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.host.lifecycle.requestSync = { node.syncs++; kotlinx.coroutines.awaitCancellation() }
        node.frames.emit(status("T"))
        node.frames.emit(end(null))
        testScheduler.advanceTimeBy(90_000)
        assertEquals(1, node.syncs)
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(2, node.syncs)
        assertEquals("UNKNOWN", viewer.states().last())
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
        assertEquals("turn_closed", journalEntries(node.journal).last().kind)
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

    @Test fun disconnectDrainsTheNextReplyBeforeUnknown() = runTest { drainBeforeReset(false) }

    @Test fun newerGenerationDrainsTheNextReplyBeforeUnknown() = runTest { drainBeforeReset(true) }

    private suspend fun kotlinx.coroutines.test.TestScope.drainBeforeReset(newGeneration: Boolean) {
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
        val expected = listOf("turn_open", "stream_delta", "turn_closed", "turn_open", "stream_delta", "stream_delta")
        assertEquals(expected, entries.map { it.kind })
        assertEquals(listOf("second", "third"), entries.takeLast(2).map { it.payload?.text("content") })
        assertEquals(1, entries.takeLast(3).map { it.turn }.distinct().size)
        assertEquals("UNKNOWN", viewer.states().last { it != "stream_delta" && it != "V" })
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

    @Test fun mismatchedOrAnonymousEndInvalidates() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        for (id in listOf("U", null)) {
            node.frames.emit(status("T"))
            node.frames.emit(end(id))
            testScheduler.runCurrent()
            assertEquals("UNKNOWN", viewer.states().last())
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
}
