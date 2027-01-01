package ca.oculair.baken.data.timeline.session

import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.timeline.CanonicalPendingLocalStore
import ca.oculair.baken.data.timeline.memory.InMemoryTimelineStore
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.data.runtime.AppServerQueueSnapshot
import ca.oculair.baken.data.runtime.TurnRuntimeKey
import ca.oculair.baken.data.transport.appserver.AppServerQueueItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HostQueueRowsTest {
    @Test fun confirmedQueueRemovalSurvivesReopen() = runTest {
        val ledger = InMemoryTimelineStore()
        val pending = CanonicalPendingLocalStore(ledger)
        val scope = TimelineScope("backend", "conversation")
        val record = CanonicalPendingLocalStore.Record("removed", "same", emptyList(), "2026-09-08T00:00:00Z")
        pending.save(scope, record)
        pending.save(scope, record.copy(otid = "kept"))
        pending.mark(scope, record.otid, CanonicalPendingLocalStore.Delivery.Sent)
        pending.removeCancelled(scope, record.otid)
        assertEquals(listOf("kept"), CanonicalPendingLocalStore(ledger).load(scope).map { it.otid })
    }

    @Test fun confirmedRemoveClearsAlreadyHeldBubble() {
        val id = "client-beta"
        val overlay = ca.oculair.baken.data.timeline.handover.HandedOverPrompts<String>({ it }, { 100L })
        overlay.hold(listOf(id), emptySet(), 0L)
        assertEquals(listOf(id), overlay.hold(emptyList(), emptySet(), 0L))
        overlay.forget(id)
        assertEquals(emptyList(), overlay.hold(emptyList(), emptySet(), 0L))
    }

    @Test fun snapshotAloneControlsWaitingAndPause() = runTest {
        val key = TurnRuntimeKey("agent", "conversation")
        val item = AppServerQueueItem("host", "client")
        val snapshots = MutableStateFlow(mapOf(key to AppServerQueueSnapshot(listOf(item, AppServerQueueItem("anonymous")))))
        val calls = mutableListOf<String>()
        val rows = HostQueueRows(key, snapshots, remove = { item, _ -> calls.add(item) }, resumeHost = { calls.add("resume") })
        assertEquals(listOf("client"), rows.queue.first().items.map { it.id.value })
        assertEquals(false, rows.queue.first().paused)
        rows.sendNow(QueuedSendId("client"))
        snapshots.value = mapOf(key to AppServerQueueSnapshot(listOf(item), paused = true))
        assertEquals(true, rows.queue.first().paused)
        rows.sendNow(QueuedSendId("client"))
        rows.cancel(QueuedSendId("client"))
        assertEquals(false, rows.queue.first().isEmpty)
        snapshots.value = emptyMap()
        rows.cancel(QueuedSendId("client"))
        assertEquals(true, rows.queue.first().isEmpty)
        assertEquals(listOf("resume", "host"), calls)
    }

    @Test fun confirmedPromptDropsStaleWaitingBadgeWithoutEmptySnapshot() = runTest {
        val key = TurnRuntimeKey("agent-local-1", "local-conv-82")
        val snapshot = AppServerQueueSnapshot(listOf(AppServerQueueItem("q-2", "beta")))
        val pending = MutableStateFlow(setOf("beta"))
        val rows = HostQueueRows(key, MutableStateFlow(mapOf(key to snapshot)), { _, _ -> error("stale tap") }, {}, pending)
        assertEquals(false, rows.queue.first().isEmpty)
        pending.value = emptySet()
        assertEquals(true, rows.queue.first().isEmpty)
        rows.cancel(QueuedSendId("beta"))
    }

    @Test fun repeatedTapReportsOneRefusal() = runTest {
        var calls = 0
        val failures = mutableListOf<String>()
        val commands = QueueCommands(this) { failures.add(it) }
        repeat(2) { commands.submit("Remove failed.") { calls++; false } }
        testScheduler.advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(listOf("Remove failed."), failures)
        commands.submit("Resume failed.") { error("lost connection") }
        testScheduler.advanceUntilIdle()
        assertEquals("Resume failed.", failures.last())
    }

    @Test fun replayRequiresOwnReceiptAndUsesHostContent() {
        val item = AppServerQueueItem("q", "client", "message", "user", "2026-12-31T20:00:00Z")
        item.content = kotlinx.serialization.json.JsonPrimitive("shellprobe")
        assertEquals(null, item.replayedPrompt(null))
        val own = checkNotNull(item.replayedPrompt("2026-12-31T19:59:00Z"))
        assertEquals("shellprobe", own.content)
        assertEquals(item.enqueuedAt, own.sentAt)
        assertEquals(null, item.copy(source = "agent").replayedPrompt(own.sentAt))
    }
}
