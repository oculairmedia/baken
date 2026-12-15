package com.letta.mobile.data.node.carrier.iroh

import com.letta.mobile.data.node.carrier.NodeLinkClosure
import computer.iroh.Connection
import computer.iroh.NoHandle
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class IrohOutboundConnectionTest {
    @Test
    fun keepAliveSendsOneByteEveryFifteenSecondsUntilTheLinkCloses() = runTest {
        val core = IrohLinkCore(Connection(NoHandle), backgroundScope)
        val packets = mutableListOf<ByteArray>()
        val task = core.startKeepAlive { packets.add(it.copyOf()) }
        advanceTimeBy(15.seconds.inWholeMilliseconds)
        assertTrue(packets.isEmpty())
        runCurrent()
        assertContentEquals(byteArrayOf(0), packets.single())
        advanceTimeBy(15.seconds.inWholeMilliseconds)
        runCurrent()
        assertEquals(2, packets.size)

        core.close(NodeLinkClosure.NORMAL)
        advanceTimeBy(30.seconds.inWholeMilliseconds)
        assertTrue(task.isCancelled)
        assertEquals(2, packets.size)
    }

    @Test
    fun datagramFailureStopsKeepAliveWithoutDeclaringThePeerLost() = runTest {
        val core = IrohLinkCore(Connection(NoHandle), backgroundScope)
        var attempts = 0
        val task = core.startKeepAlive {
            attempts++
            error("datagrams unavailable")
        }
        advanceTimeBy(45.seconds.inWholeMilliseconds)
        assertEquals(1, attempts)
        assertTrue(task.isCompleted)
        assertNull(core.closure.value)
    }
}
