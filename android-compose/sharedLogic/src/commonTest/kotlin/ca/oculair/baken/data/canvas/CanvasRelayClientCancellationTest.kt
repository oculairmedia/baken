package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.model.CanvasOpId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.storage.AssetRef
import ca.oculair.baken.data.storage.AssetStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A canvas edit runs in the board's own scope, so leaving the board cancels it, possibly while it is
 * still going up. The connection is healthy, so what was cut off must still reach the host over it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CanvasRelayClientCancellationTest {
    /** A healthy connection on which the first message matching [stallOn] stays in flight until its sender is cancelled. */
    private class StallingConnection(
        private val inner: TestConnection,
        private val stallOn: (CanvasRelayMessage) -> Boolean,
    ) : CanvasRelayConnection by inner {
        var stalled = false
            private set

        override suspend fun send(message: CanvasRelayMessage) {
            if (!stalled && stallOn(message)) {
                stalled = true
                awaitCancellation()
            }
            inner.send(message)
        }
    }

    /** Refs are shaped like real ones but derived from a plain hash, which is enough to tell assets apart. */
    private class TestAssets : AssetStore {
        private val stored = mutableMapOf<String, Pair<String, ByteArray>>()

        override fun put(mediaType: String, bytes: ByteArray): AssetRef {
            val ref = "sha256:" + bytes.contentHashCode().toUInt().toString(16).padStart(64, '0')
            stored[ref] = mediaType to bytes
            return AssetRef(ref, mediaType, bytes.size.toLong())
        }

        override fun get(ref: String): ByteArray? = stored[ref]?.second
        override fun has(ref: String): Boolean = ref in stored
        override fun mediaType(ref: String): String? = stored[ref]?.first
    }

    private val topic = CanvasRelayProtocol.conversationTopic(ConversationId("conv-1"))
    private val first = CanvasOpId("op-first")
    private val next = CanvasOpId("op-next")
    private val hostLog = InMemoryCanvasRelayStore()
    private val hostAssets = TestAssets()
    private val phoneAssets = TestAssets()

    /** Adds an element that shows [image], or plain text without one. */
    private fun element(op: CanvasOpId, lamport: Long, image: AssetRef? = null) = CanvasOp.AddElementOp(
        op.value, CanvasSession.LOCAL_USER_ACTOR_ID, lamport, "el-${op.value}",
        """{"id":"el-${op.value}","type":"Text","text":"${image?.ref ?: op.value}"}""",
    )

    private suspend fun hostOps(): List<String> = hostLog.readAfter(topic, 0L, 100).map { it.op.opId }

    private suspend fun TestScope.connectedPhone(stallOn: (CanvasRelayMessage) -> Boolean): Pair<TestApp, StallingConnection> {
        val host = CanvasRelayHost(hostLog, hostId = { "host-1" }, assets = hostAssets)
        val phone = TestApp("phone", backgroundScope, assets = phoneAssets).open("conv-1")
        phone.client.expectHost(true)
        val connection = StallingConnection(TestConnection.to(host, "phone"), stallOn)
        backgroundScope.launch { phone.client.run(connection) }
        runCurrent()
        return phone to connection
    }

    /** Makes [op] from a board that is closed while the connection still has part of it in flight. */
    private fun TestScope.editThenLeave(phone: TestApp, connection: StallingConnection, op: CanvasOp) {
        val board = backgroundScope.launch { phone.edit(op) }
        runCurrent()
        assertTrue(connection.stalled, "the edit was cut off while it was going up")
        board.cancel()
        runCurrent()
    }

    @Test
    fun editsReachTheHostWhenNothingIsCancelled() = runTest {
        val (phone, _) = connectedPhone { false }
        val image = phoneAssets.put("image/png", ByteArray(CanvasRelayHost.ASSET_CHUNK_BYTES * 2) { it.toByte() })
        phone.edit(element(first, 5, image))
        phone.edit(element(next, 6, image))
        runCurrent()
        assertEquals(listOf("op-first", "op-next"), hostOps())
        assertTrue(hostAssets.has(image.ref))
    }

    @Test
    fun anEditCutOffByLeavingTheBoardStillReachesTheHost() = runTest {
        val (phone, connection) = connectedPhone { it is CanvasRelayMessage.Publish && it.op.opId == "op-first" }
        editThenLeave(phone, connection, element(first, 5))
        assertTrue("op-first" in phone.opIds(), "the edit was saved on this device")

        phone.edit(element(next, 6))
        advanceTimeBy(10.minutes)
        runCurrent()

        assertEquals(setOf("op-first", "op-next"), hostOps().toSet())
    }

    /** The board is closed after the edit was queued and before it was claimed for the connection. */
    @Test
    fun anEditCutOffRightAfterItWasQueuedStillReachesTheHost() = runTest {
        val queued = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val store = InMemoryCanvasDeliveryStore()
        var reservations = 0
        val held = object : CanvasDeliveryStore by store {
            override suspend fun enqueue(topic: String, opIds: Collection<CanvasOpId>) {
                store.enqueue(topic, opIds)
                // Joining a host queues too (nothing, here), and the session reserves the edit when it logs it. Held is
                // the second reservation of the edit: the one publish makes.
                if (first !in opIds || ++reservations < 2) return
                queued.complete(Unit)
                goOn.await()
            }
        }
        val opLog = InMemoryCanvasOpLog()
        val documents = InMemoryCanvasDocumentStore()
        val client = CanvasRelayClient(opLog, held, topicOf = { documents.relayTopicOf(it) }, assets = phoneAssets, closedBoard = null)
        val session = CanvasSession.getOrCreateForConversation(
            documents, ConversationId("conv-1"), CanvasConversationOptions(opLog = opLog, syncTransport = client),
        )
        session.startSync(backgroundScope)
        client.expectHost(true)
        val host = CanvasRelayHost(hostLog, hostId = { "host-1" }, assets = hostAssets)
        val connection = TestConnection.to(host, "phone")
        backgroundScope.launch { client.run(connection) }
        runCurrent()
        assertTrue(connection.sent.any { it is CanvasRelayMessage.Join }, "the board joined before the edit: ${connection.sent}")

        val board = backgroundScope.launch { session.applyLocal(element(first, 5)) }
        queued.await()
        board.cancel()
        goOn.complete(Unit)
        advanceTimeBy(10.minutes)
        runCurrent()

        val state = "sent ${connection.sent}, still queued ${store.queued(topic)}, board ${board.isCancelled}"
        assertEquals(listOf("op-first"), hostOps(), "sent over the same connection, without another edit; $state")
    }

    @Test
    fun anImageCutOffByLeavingTheBoardIsSentWithTheNextEditThatUsesIt() = runTest {
        val (phone, connection) = connectedPhone { it is CanvasRelayMessage.AssetPut && it.index == 1 }
        val image = phoneAssets.put("image/png", ByteArray(CanvasRelayHost.ASSET_CHUNK_BYTES * 2) { it.toByte() })
        editThenLeave(phone, connection, element(first, 5, image))

        phone.edit(element(next, 6, image))
        advanceTimeBy(10.minutes)
        runCurrent()

        assertTrue("op-next" in hostOps(), "the next edit reached the host")
        assertTrue(hostAssets.has(image.ref), "the host never got the image that edit shows")
    }
}
