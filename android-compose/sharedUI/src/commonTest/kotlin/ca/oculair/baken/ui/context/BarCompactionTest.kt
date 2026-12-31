package ca.oculair.baken.ui.context

import ca.oculair.baken.data.compaction.CompactionOutcome
import kotlinx.coroutines.test.runTest
import ca.oculair.baken.data.compaction.key
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

class BarCompactionTest {
    @Test
    fun waitForLocalBackgroundAndRemoteTurns() = runTest {
        val bar = BarCompaction()
        bar.tap()
        val hidden = ca.oculair.baken.data.chat.stop.ChatStop.Hidden
        val active = listOf(
            replyActive(true, hidden, false),
            replyActive(false, hidden, ca.oculair.baken.data.presence.RunPhase.WORKING.isBusy),
            replyActive(false, ca.oculair.baken.data.chat.stop.ChatStop.Stopping, false),
        )
        active.forEach { bar.runIfReady(it) { error("reply still active") } }
        assertEquals(true, bar.waiting)
        bar.runIfReady(replyActive(false, hidden, false)) { CompactionOutcome.Pending }
        assertEquals(CompactionOutcome.Pending, bar.outcome)
    }

    @Test
    fun dismissCancelsAndEscalatesOnlyOnceUntilCompacted() = runTest {
        val request = ca.oculair.baken.data.compaction.CompactionRequest(ca.oculair.baken.data.model.AgentId("test"), null)
        val memory = ca.oculair.baken.data.clientstore.compactionDismissals(null)
        val bar = BarCompaction(request = request, initial = memory.saved(request.key).first()) {
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { memory.save(request.key, it) }
        }
        bar.tap()
        bar.dismiss(0.9f)
        bar.runIfReady(false) { error("dismissed") }
        val reopened = BarCompaction(request = request, initial = memory.saved(request.key).first()) {
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { memory.save(request.key, it) }
        }
        assertEquals(true, reopened.hidden(0.96f))
        assertEquals(false, reopened.hidden(0.97f))
        reopened.dismiss(0.97f)
        assertEquals(true, reopened.hidden(1f))
        reopened.tap()
        reopened.runIfReady(false) {
            CompactionOutcome.Compacted(ca.oculair.baken.data.compaction.ConversationCompactResult("test"))
        }
        assertEquals(false, reopened.hidden(0.9f))
        assertEquals(null, memory.saved(request.key).first())
    }

    @Test
    fun secondTapCancels() = runTest {
        val bar = BarCompaction()
        repeat(2) { bar.tap() }
        assertEquals(false, bar.waiting)
        bar.runIfReady(false) { error("cancelled") }
    }

    @Test
    fun waitsForReplyAndConsumesOnlyOneTap() = runTest {
        val bar = BarCompaction()
        var calls = 0
        val compact = suspend { calls++; CompactionOutcome.Pending }
        bar.tap()
        bar.runIfReady(true, compact)
        assertEquals(0, calls)
        repeat(2) { bar.runIfReady(false, compact) }
        assertEquals(1, calls)
        assertEquals(CompactionOutcome.Pending, bar.outcome)
    }
}
