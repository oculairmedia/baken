package com.letta.mobile.data.node.carrier.iroh

import com.letta.mobile.data.node.carrier.NodeFrame
import com.letta.mobile.data.node.carrier.NodeLinkClosure
import com.letta.mobile.data.transport.iroh.IrohFrameCodec
import computer.iroh.Connection
import computer.iroh.NoHandle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

class IrohLinkCoreLaneEndTest {
    @Test
    fun onlyAuthenticationCloseCodesStopRedialEvenWhenTheReasonIsMissingOrDifferent() {
        for (refusal in listOf(NodeLinkClosure.PEER_REVOKED, NodeLinkClosure.AUTH_FAILURES, NodeLinkClosure.AUTH_RATE_LIMITED)) {
            assertEquals(true, refusal.copy(reason = "").authenticationDenied)
        }
        assertEquals(true, NodeLinkClosure(4403L, "peer_not_allowed").authenticationDenied)
        assertEquals(false, NodeLinkClosure.LOST.copy(reason = "peer_revoked").authenticationDenied)
        assertEquals(false, NodeLinkClosure.NORMAL.authenticationDenied)
    }

    @Test
    fun permanentLaneEofClosesLinkAsLost() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val core = IrohLinkCore(Connection(NoHandle), scope)
            val sink = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
            core.whenEnded { sink.close() }
            core.readFrom(frameThenEof(), sink, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = false)

            assertEquals(NodeFrame.decode(FRAME), withTimeout(TIMEOUT) { sink.receive() })
            assertEquals(NodeLinkClosure.LOST, withTimeout(TIMEOUT) { core.closure.first { it != null } })
            assertTrueClosed(sink)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun permanentLaneResetEndsAnOtherwiseOpenLink() = runTest {
        val core = IrohLinkCore(connectionReporting(null), backgroundScope)
        val sink = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        core.whenEnded { sink.close() }
        core.watchConnection()
        core.readFrom({ error("stream reset") }, sink, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = false)

        assertTrueClosed(sink)
        assertEquals(NodeLinkClosure.LOST, core.closure.value)
        core.close(NodeLinkClosure.NORMAL)
        assertEquals(NodeLinkClosure.LOST, core.closure.value)
    }

    @Test
    fun aReadFailureBeforeTheWatcherPreservesTheReportedPeerClosure() = runTest {
        for (reported in listOf(NodeLinkClosure.AUTH_FAILURES, NodeLinkClosure.PEER_REVOKED, NodeLinkClosure.AUTH_RATE_LIMITED)) {
            val connection = connectionReporting("closed by peer: ${reported.reason} (code ${reported.code})")
            val core = IrohLinkCore(connection, backgroundScope)
            val sink = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
            core.watchConnection()
            core.readFrom({ error("connection closed") }, sink, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)

            assertTrueClosed(sink)
            assertEquals(reported, core.closure.value)
        }
    }

    @Test
    fun aCallResetFailsItsReaderAndLeavesTheLinkUsable() = runTest {
        val core = IrohLinkCore(connectionReporting(null), backgroundScope)
        val broken = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        core.readFrom({ error("call reset") }, broken, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        val failure = assertIs<IllegalStateException>(broken.receiveCatching().exceptionOrNull())
        assertEquals("call reset", failure.message)
        assertNull(core.closure.value)

        val next = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        core.readFrom(frameThenEof(), next, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        assertEquals(NodeFrame.decode(FRAME), next.receive())
        assertTrueClosed(next)
        assertNull(core.closure.value)
    }

    @Test
    fun callReaderCancellationDoesNotBecomeAReset() = runTest {
        val core = IrohLinkCore(connectionReporting(null), backgroundScope)
        val sink = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        val source: suspend (UInt) -> ByteArray = { throw kotlinx.coroutines.CancellationException("cancelled") }
        core.readFrom(source, sink, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        val result = sink.receiveCatching()
        assertTrue(result.isClosed)
        assertNull(result.exceptionOrNull())
        assertNull(core.closure.value)
    }

    @Test
    fun callLaneEofClosesOnlyItsSink() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val core = IrohLinkCore(Connection(NoHandle), scope)
            val sink = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
            core.readFrom(frameThenEof(), sink, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)

            assertEquals(NodeFrame.decode(FRAME), withTimeout(TIMEOUT) { sink.receive() })
            assertTrueClosed(sink)
            assertNull(core.closure.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun badReplyFramingFailsOnlyThatCallAndTheNextCallCanComplete() = runTest {
        val core = IrohLinkCore(Connection(NoHandle), backgroundScope)
        val broken = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        val oversized = byteArrayOf(0x00, 0x20, 0x00, 0x01)
        core.readFrom({ oversized }, broken, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        assertIs<IrohFrameCodec.ProtocolException>(broken.receiveCatching().exceptionOrNull())
        assertNull(core.closure.value)

        val next = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        core.readFrom(frameThenEof(), next, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        assertEquals(NodeFrame.decode(FRAME), next.receive())
        assertTrueClosed(next)
        assertNull(core.closure.value)
    }

    @Test
    fun malformedJsonStillClosesTheLinkOnACallLane() = runTest {
        val core = IrohLinkCore(Connection(NoHandle), backgroundScope)
        val sink = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        core.readFrom(frameThenEof("[]"), sink, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        assertEquals(IrohLinkCore.MALFORMED_FRAME, core.closure.first { it != null })
        assertTrueClosed(sink)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun linkShutdownClosesOnlyPendingCallsEvenBeforeTheirReadersStart() = runTest {
        val core = IrohLinkCore(Connection(NoHandle), backgroundScope)
        val completed = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        var closes = 0
        val counted = object : SendChannel<NodeFrame> by completed {
            override fun close(cause: Throwable?): Boolean {
                closes++
                return completed.close(cause)
            }
        }
        core.readFrom({ byteArrayOf() }, counted, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        runCurrent()
        assertEquals(1, closes)

        val pending = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
        core.readFrom({ error("reader should not start") }, pending, { IrohLinkCore.MAX_FRAME_BYTES }, closeAtEnd = true)
        core.close(NodeLinkClosure.NORMAL)
        assertTrue(pending.tryReceive().isClosed)
        runCurrent()
        assertEquals(1, closes, "the completed lane's close hook was unregistered")
    }

    /** Hold back the asynchronous watcher so only the stream reader can observe this connection state. */
    private fun connectionReporting(reason: String?): Connection = object : Connection(NoHandle) {
        override fun closeReason(): String? = reason
        override suspend fun closed(): String = kotlinx.coroutines.awaitCancellation()
    }

    private suspend fun assertTrueClosed(sink: Channel<NodeFrame>) {
        assertEquals(true, withTimeout(TIMEOUT) { sink.receiveCatching().isClosed })
    }

    private fun frameThenEof(text: String = FRAME): suspend (UInt) -> ByteArray {
        var sent = false
        return {
            if (sent) byteArrayOf() else {
                sent = true
                IrohFrameCodec.encodeFrame(text)
            }
        }
    }

    private companion object {
        const val FRAME = """{"type":"test"}"""
        val TIMEOUT = 2.seconds
    }
}
