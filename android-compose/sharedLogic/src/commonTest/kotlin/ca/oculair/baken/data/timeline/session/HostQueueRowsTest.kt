package ca.oculair.baken.data.timeline.session

import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.runtime.AppServerQueueSnapshot
import ca.oculair.baken.data.runtime.TurnRuntimeKey
import ca.oculair.baken.data.transport.appserver.AppServerQueueItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HostQueueRowsTest {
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
}
