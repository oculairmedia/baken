package com.letta.mobile.data.node.carrier.iroh

import com.letta.mobile.data.node.carrier.NodeLinkClosure
import computer.iroh.Connection
import computer.iroh.NoHandle
import computer.iroh.PathChangeCallback
import computer.iroh.PathEventCallback
import computer.iroh.PathSnapshot
import computer.iroh.WatchHandle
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
    fun pathWatchesStayOpenUntilTheLinkEndsAndCloseExactlyOnce() = runTest {
        val connection = WatchedConnection()
        val core = IrohLinkCore(connection, backgroundScope)
        core.observeOutbound(connection)
        runCurrent()
        assertEquals(listOf("paths", "events"), connection.installed)
        assertTrue(connection.released.isEmpty())

        core.close(NodeLinkClosure.NORMAL)
        runCurrent()
        core.close(NodeLinkClosure.LOST)
        runCurrent()
        assertEquals(listOf("events", "paths"), connection.released)
    }

    @Test
    fun failedEventRegistrationReleasesTheSnapshotWatchWithoutClosingTheLink() = runTest {
        val connection = WatchedConnection { error("watch registration failed") }
        val core = IrohLinkCore(connection, backgroundScope)
        core.observeOutbound(connection)
        runCurrent()
        assertEquals(listOf("paths"), connection.released)
        assertNull(core.closure.value)
        core.close(NodeLinkClosure.NORMAL)
        runCurrent()
        assertEquals(listOf("paths"), connection.released)
    }

    @Test
    fun linkClosingDuringRegistrationReleasesTheLateWatchToo() = runTest {
        lateinit var core: IrohLinkCore
        val connection = WatchedConnection { core.close(NodeLinkClosure.LOST) }
        core = IrohLinkCore(connection, backgroundScope)
        core.observeOutbound(connection)
        runCurrent()
        assertEquals(listOf("paths", "events"), connection.installed)
        assertEquals(listOf("events", "paths"), connection.released)
    }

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

    private class WatchedConnection(private val beforeEvents: () -> Unit = {}) : Connection(NoHandle) {
        val installed = mutableListOf<String>()
        val released = mutableListOf<String>()

        override fun paths(): List<PathSnapshot> = emptyList()

        override fun watchPaths(callback: PathChangeCallback): WatchHandle = register("paths")

        override fun watchPathEvents(callback: PathEventCallback): WatchHandle {
            beforeEvents()
            return register("events")
        }

        override fun close(errorCode: Long, reason: ByteArray) = Unit

        private fun register(name: String): WatchHandle {
            installed += name
            return object : WatchHandle(NoHandle) {
                override fun close() {
                    released += name
                }
            }
        }
    }
}
