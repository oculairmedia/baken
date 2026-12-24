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

    @Test fun replayedTerminalDuringSyncCannotDecideState() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T"))
        testScheduler.runCurrent()
        node.host.lifecycle.connect(controllerRunning { kotlinx.coroutines.flow.emptyFlow() })
        testScheduler.runCurrent()
        node.frames.emit(end("T"))
        testScheduler.runCurrent()
        assertEquals(listOf("T"), viewer.states())
        node.frames.emit(status("U"))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "U"), viewer.states())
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
