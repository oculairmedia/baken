package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.RUN
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.assistant
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.idleLoopStatus
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.loopStatus
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.serverStartedTurn
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.turnFinished
import ca.oculair.baken.data.runtime.LoopPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class JournalRecoveryTest {
    @Test fun ordinaryTurnNeedsNoSync() = runTest {
        val node = startedTurnNode { emptySet() }
        node.serveSync()
        serverStartedTurn().forEach { node.frames.emit(it) }
        testScheduler.runCurrent()
        assertEquals(0, node.syncs)
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun missedStartConfirmedBeforeTerminal() = runTest {
        val node = startedTurnNode { emptySet() }
        node.snapshot = decode(loopStatus(LoopPhase.ProcessingResponse, listOf(RUN)))
        node.serveSync()
        node.frames.emit(decode(assistant("visible")))
        testScheduler.runCurrent()
        assertEquals(1, node.syncs)
        assertEquals("turn_open", journalEntries(node.journal).first().kind)
        node.frames.emit(turnFinished())
        testScheduler.runCurrent()
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun missedWholeTurnCannotClaimReplayedTerminal() = runTest {
        val node = startedTurnNode { emptySet() }
        node.pending = turnFinished()
        node.snapshot = decode(idleLoopStatus())
        node.serveSync()
        node.frames.emit(decode(assistant("visible")))
        testScheduler.runCurrent()
        assertEquals(1, node.syncs)
        assertEquals(listOf("sync_response"), node.responses)
        assertEquals("false", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun silenceSyncCanConfirmTheSameLease() = runTest {
        val node = startedTurnNode { emptySet() }
        node.snapshot = decode(loopStatus(LoopPhase.ProcessingResponse, listOf(RUN)))
        node.serveSync()
        serverStartedTurn().take(3).forEach { node.frames.emit(it) }
        testScheduler.advanceTimeBy(SERVER_TURN_SILENCE_MS + SILENCE_CHECK_MS)
        testScheduler.runCurrent()
        assertEquals(1, node.syncs)
        assertEquals("stream_delta", journalEntries(node.journal).last().kind)
        node.frames.emit(turnFinished())
        testScheduler.runCurrent()
        assertEquals("true", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }

    @Test fun unansweredSyncDoesNotSpinOrClaimAnEnd() = runTest {
        val node = startedTurnNode { emptySet() }
        node.serveSync()
        node.frames.emit(decode(assistant("visible")))
        testScheduler.runCurrent()
        assertEquals("turn_open", journalEntries(node.journal).first().kind)
        testScheduler.advanceTimeBy(SERVER_TURN_SILENCE_MS + 3 * SILENCE_CHECK_MS)
        testScheduler.runCurrent()
        assertEquals(1, node.syncs)
        assertEquals("false", journalEntries(node.journal).last().payload?.get("terminal_observed").toString())
    }
}
