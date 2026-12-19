package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import computer.iroh.Connection
import computer.iroh.NoHandle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class IrohCarrierOwnershipTest {
    @Test
    fun controlResetEndsTheLinkBeforeAnotherWriteAndKeepsPeerRefusalCodes() = runTest {
        for (expected in listOf(NodeLinkClosure.LOST, NodeLinkClosure.PEER_REVOKED, NodeLinkClosure.AUTH_FAILURES)) {
            val connection = object : Connection(NoHandle) {
                override fun closeReason(): String? = when (expected) {
                    NodeLinkClosure.LOST -> null
                    else -> "closed by peer: ${expected.reason} (code ${expected.code})"
                }
            }
            val core = IrohLinkCore(connection, backgroundScope)
            val lock = Mutex()
            var attempts = 0
            repeat(2) {
                val error = assertFailsWith<NodeCarrierException> {
                    core.writeTo(lock, permanent = true) {
                        attempts++
                        error("permanent stream reset")
                    }
                }
                assertEquals(NodeCarrierFailure.Closed(expected), error.failure)
                assertEquals(expected, core.closure.value)
            }
            assertEquals(1, attempts)
        }
    }

    @Test
    fun cancellationOversizeAndIndividualCallResetLeaveControlUsable() = runTest {
        val connection = object : Connection(NoHandle) {
            override fun closeReason(): String? = null
        }
        val core = IrohLinkCore(connection, backgroundScope)
        val lock = Mutex()
        val cancelled = CancellationException("caller left")
        assertSame(cancelled, assertFailsWith<CancellationException> {
            core.writeTo(lock, permanent = true) { throw cancelled }
        })
        assertFailsWith<IrohFrameCodec.FrameTooLargeException> {
            core.writeTo(lock, permanent = true) { IrohFrameCodec.encodeFrame("too large", maxFrameBytes = 1) }
        }
        assertFailsWith<NodeCarrierException> {
            core.writeTo(Mutex(), permanent = false) { error("call stream reset") }
        }
        var sent = false
        core.writeTo(lock, permanent = true) { sent = true }
        assertEquals(true, sent)
        assertNull(core.closure.value)
    }

    @Test
    fun aConnectionReturnedAfterTheDialTimeoutIsAbandonedExactlyOnce() = runTest {
        val connection = Connection(NoHandle)
        val closed = mutableListOf<Connection>()
        val result = connectWithin(1.seconds, { closed += it }) {
            withContext(NonCancellable) { delay(2.seconds) }
            connection
        }
        assertNull(result)
        assertSame(connection, closed.single())
    }

    @Test
    fun anOuterTimeoutPropagatesAndOnlyTheLateConnectionIsAbandoned() = runTest {
        val connection = Connection(NoHandle)
        val closed = mutableListOf<Connection>()
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(1.seconds) {
                connectWithin(10.seconds, { closed += it }) {
                    withContext(NonCancellable) { delay(2.seconds) }
                    connection
                }
            }
        }
        assertSame(connection, closed.single())
        val next = Connection(NoHandle)
        assertSame(next, connectWithin(1.seconds, { closed += it }) { next })
        assertEquals(1, closed.size)
    }
}
