package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.HostId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RelayFirstWriteTest {
    private class Store : CanvasDocumentStore by InMemoryCanvasDocumentStore(), CanvasStorageHealth {
        override val storageFaults = MutableStateFlow(emptyList<CanvasStorageFault>())
        override fun saveFailureGeneration(canvasId: CanvasId) = 0L
    }

    private class InterruptedLog(private val inner: CanvasOpLog = InMemoryCanvasOpLog()) : CanvasOpLog by inner {
        var stop = true
        override suspend fun append(canvasId: CanvasId, op: CanvasOp) {
            check(!stop) { "interrupted before append" }
            inner.append(canvasId, op)
        }
    }

    private val first = CanvasThemeFixture.first
    private val next = first.copy(opId = "local", elementId = "local", elementJson = """{"id":"local"}""")

    @Test fun readOnlyFirstEntry() = refused(false)
    @Test fun readOnlyGapAndLaterEntry() = refused(true)

    private fun refused(gap: Boolean) = runTest {
        val store = Store()
        val log = InMemoryCanvasOpLog()
        val id = CanvasSession.create(store).canvasId
        val closed = StoreCanvasClosedBoardApplier(store, log)
        store.storageFaults.value = listOf(CanvasStorageFault(CanvasStorageFault.Kind.READ_ONLY, null, id, null, "locked", 1L))
        assertTrue(runCatching { closed.apply(id, first, null, false) }.isFailure)
        if (gap) assertTrue(runCatching { closed.apply(id, next, null, null) }.isFailure)
        store.storageFaults.value = emptyList()
        assertTrue(log.unsettled(id).isEmpty())
        assertTrue(checkNotNull(store.get(id)).sceneJson.isBlank())
        closed.apply(id, first, null, false)
        closed.apply(id, next, null, null)
        assertFalse("_followTheme" in checkNotNull(store.get(id)).sceneJson)
    }

    @Test fun interruptedAppendReplaysAndAdvancesCursor() = runTest {
        val log = InterruptedLog()
        val app = TestApp("reader", backgroundScope, opLog = log).open("restart")
        val host = CanvasRelayHost(InMemoryCanvasRelayStore(), { "host-1" })
        val topic = CanvasRelayProtocol.conversationTopic(ConversationId("restart"))
        val writer = host.connect("writer") { }
        writer.receive(CanvasRelayMessage.Join(topic, "restart"))
        writer.receive(CanvasRelayMessage.Publish(topic, first, true))
        app.connect(host)
        runCurrent()
        assertTrue("_followTheme" in app.scene())
        val revision = app.session.document.value?.revision
        assertEquals(0L, app.delivery.cursor(HostId("host-1"), topic))
        app.disconnect()
        app.close()
        log.stop = false
        val reopened = TestApp("again", backgroundScope, log, app.delivery, app.documents).open("restart")
        reopened.connect(host)
        runCurrent()
        assertEquals(listOf(first.opId), reopened.opIds())
        assertEquals(revision, reopened.session.document.value?.revision)
        assertTrue("_followTheme" in reopened.scene())
        assertEquals(1L, app.delivery.cursor(HostId("host-1"), topic))
    }

    @Test fun replayCannotReplaceInterveningInk() = interruptedReplace(false)
    @Test fun replayCannotReplaceInterveningInkInsideBatch() = interruptedReplace(true)

    private fun interruptedReplace(batch: Boolean) = runTest {
        val store = InMemoryCanvasDocumentStore()
        val log = InterruptedLog()
        val id = CanvasSession.create(store).canvasId
        val closed = StoreCanvasClosedBoardApplier(store, log)
        val replace = CanvasOp.ReplaceSceneOp("replace", first.actorId, 1L, CanvasThemeFixture.LEGACY)
        val op = if (batch) CanvasOp.BatchOp("batch", first.actorId, 1L, listOf(replace)) else replace
        assertTrue(runCatching { closed.apply(id, op, null, false) }.isFailure)
        assertTrue(checkNotNull(store.get(id)).sceneJson.isNotBlank())
        log.stop = false
        val board = checkNotNull(CanvasSession.open(store, id, CanvasConversationOptions(opLog = log)))
        board.applyLocal(next)
        val edited = board.sceneJsonOrEmpty()
        closed.apply(id, op, null, false)
        assertEquals(edited, checkNotNull(store.get(id)).sceneJson)
        assertEquals(1, log.getOps(id, 0L).count { it.opId == op.opId })
        assertTrue(log.unsettled(id).isEmpty())
    }
}
