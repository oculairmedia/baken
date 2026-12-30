package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.node.carrier.iroh.irohHolderHandler
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HOLDER_RECORD_FRAME_BYTES
import ca.oculair.baken.data.node.carrier.turn.HolderImport
import ca.oculair.baken.data.node.carrier.turn.HolderRecordExchange
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.node.carrier.turn.HolderRecordPlacement
import ca.oculair.baken.data.node.carrier.turn.serveHolderRecords
import ca.oculair.baken.data.node.joinwriter.turn.DiskHolderRecords
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue

internal class HolderRecordStreamLoopbackTest {
    @Test
    fun holderCanOpenRecordsBeforeServerAsksAQuestion(): Unit = runBlocking {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
        val server = ByteArray(32) { 7 }
        val holder = ByteArray(32) { 9 }
        val peer = TransportPeerId(nodeIdOfSecretKey(holder))
        val response = CompletableDeferred<String?>()
        val handler = irohHolderHandler({ it == peer.value }) { link ->
            link.records { stream ->
                assertEquals(peer.value, stream.peer)
                assertEquals("record", stream.readFrame(64))
                stream.writeFrame("committed", 64)
                stream.finish()
                // Returning closes the link, and that drops a reply still on its way. The real server keeps reading.
                stream.awaitClosed()
            }
        }
        withTimeout(15_000) {
            withHolderLoopback(handler, server, holder, peer, serve = { link ->
                link.records { stream ->
                    stream.writeFrame("record", 64)
                    stream.finish()
                    response.complete(stream.readFrame(64))
                }
            }) { assertEquals("committed", response.await()) }
        }
    }

    @TempDir lateinit var directory: Path

    @Test
    fun reconnectAfterBothStoresRestartContinuesPastLostCommitReply(): Unit = runBlocking {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
        val key = HolderRecordKey(AgentId("agent"), ConversationId("default"), 1u)
        val file = directory.resolve("holder")
        val turn = RequestId("turn")
        val source = DiskHolderRecords(file)
        source.append(key, turn, """{"message_type":"user_message","otid":"turn","content":"hello"}""")
        transfer(source, key, 0, 1, acknowledge = false)
        val reopened = DiskHolderRecords(file)
        transfer(reopened, key, 1, 2, acknowledge = true)
        assertEquals(emptyList(), reopened.after(key, 0, 32))
    }

    private suspend fun transfer(source: DiskHolderRecords, key: HolderRecordKey, mark: Long, end: Long, acknowledge: Boolean) {
        val server = ByteArray(32) { 7 }
        val holder = ByteArray(32) { 9 }
        val peer = TransportPeerId(nodeIdOfSecretKey(holder))
        val sink = FeedJournalStore(directory.resolve("feed")).holderRecordSink
        val received = CompletableDeferred<HolderImport>()
        val handler = irohHolderHandler({ it == peer.value }) { link ->
            link.records { stream ->
                serveHolderRecords({ stream.readFrame(HOLDER_RECORD_FRAME_BYTES) }, {
                    stream.writeFrame(it, HOLDER_RECORD_FRAME_BYTES)
                }, sink) { HolderRecordPlacement.Current }
            }
        }
        withTimeout(15_000) {
            withHolderLoopback(handler, server, holder, peer, serve = { link ->
                link.records { stream ->
                    val exchange = HolderRecordExchange({ stream.readFrame(HOLDER_RECORD_FRAME_BYTES) }, {
                        stream.writeFrame(it, HOLDER_RECORD_FRAME_BYTES)
                    })
                    received.complete(exchange.exchange(key) {
                        assertEquals(mark, it)
                        source.after(key, it, 32)
                    })
                    stream.finish()
                }
            }) {
                assertEquals(HolderImport.Committed(end), received.await())
                if (acknowledge) source.acknowledged(key, end)
            }
        }
    }
}
