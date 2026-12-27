package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.HostId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RelayDecisionIsolationTest {
    private class Store : CanvasDocumentStore by InMemoryCanvasDocumentStore(), CanvasStorageHealth {
        override val storageFaults = MutableStateFlow(emptyList<CanvasStorageFault>())
        var failed: CanvasId? = null
        override fun saveFailureGeneration(canvasId: CanvasId) = 0L
        override suspend fun awaitDurableSave(canvasId: CanvasId) = failed != canvasId
    }

    @Test fun failedDecisionDoesNotDisconnect() = isolate(false)
    @Test fun readOnlyDecisionDoesNotDisconnect() = isolate(true)

    private fun isolate(readOnly: Boolean) = runTest {
        val documents = Store()
        val app = TestApp("reader", backgroundScope, documents = documents).open("bad")
        val other = CanvasSession.getOrCreateForConversation(
            documents, ConversationId("ok"), CanvasConversationOptions(opLog = app.opLog, syncTransport = app.client),
        )
        other.startSync(backgroundScope)
        val host = CanvasRelayHost(InMemoryCanvasRelayStore(), { "host-1" })
        val link = app.connect(host)
        val writer = host.connect("writer") { }
        runCurrent()
        if (readOnly) {
            documents.storageFaults.value = listOf(
                CanvasStorageFault(CanvasStorageFault.Kind.READ_ONLY, null, app.canvasId, null, "read only", 1),
            )
        } else documents.failed = app.canvasId
        for (topic in listOf("bad", "ok")) {
            writer.receive(CanvasRelayMessage.Join("conversation:$topic", topic))
            val ink = CanvasThemeFixture.first.copy(opId = topic)
            writer.receive(CanvasRelayMessage.Publish("conversation:$topic", ink, createWithTheme = true))
        }
        runCurrent()
        assertEquals(0L, app.delivery.cursor(HostId("host-1"), "conversation:bad"))
        assertEquals(1L, app.delivery.cursor(HostId("host-1"), "conversation:ok"))
        assertTrue("_followTheme" in other.sceneJsonOrEmpty())
        documents.failed = null
        documents.storageFaults.value = emptyList()
        app.close()
        runCurrent()
        app.open("bad")
        runCurrent()
        assertTrue(link.sent.filterIsInstance<CanvasRelayMessage.Join>().count { it.topic == "conversation:bad" } >= 2)
        assertTrue("_followTheme" in app.scene())
        assertEquals(1L, app.delivery.cursor(HostId("host-1"), "conversation:bad"))
    }
}
