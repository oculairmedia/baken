package ca.oculair.baken.data.pairing.nearby

import ca.oculair.baken.data.transport.identity.TransportPeerId
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.MdnsEvent
import computer.iroh.MdnsSubscription
import computer.iroh.NoHandle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class IrohNearbyHostDiscoveryPortTest {
    private class Id : EndpointId(NoHandle) {
        var releases = 0
        override fun toBytes() = ByteArray(32) { 42 }
        override fun destroy() { releases++ }
    }

    private class Address(private val address: String) : EndpointAddr(NoHandle) {
        val peer = Id()
        var releases = 0
        override fun directAddresses() = listOf(address)
        override fun id() = peer
        override fun destroy() { releases++ }
    }

    @Test
    fun invalidAddressIsNotEofAndEachNativeHandleIsReleasedOnce() = runTest {
        val invalid = Address("0.0.0.0:1234")
        val valid = Address("192.0.2.1:1234")
        val expired = Id()
        val events = ArrayDeque(listOf(MdnsEvent.Discovered(invalid), MdnsEvent.Discovered(valid), MdnsEvent.Expired(expired)))
        val lifecycle = mutableListOf<String>()
        val subscription = object : MdnsSubscription(NoHandle) {
            override suspend fun next() = events.removeFirstOrNull()
            override suspend fun shutdown() { lifecycle.add("shutdown") }
            override fun destroy() { lifecycle.add("release") }
        }
        val port = IrohNearbyHostDiscoveryPort(object : Endpoint(NoHandle) {
            override suspend fun startMdnsScan(durationMs: UInt): MdnsSubscription {
                assertEquals(30_000u, durationMs)
                return subscription
            }
        })
        assertFailsWith<IllegalArgumentException> { port.startSearch(-1) }
        val stream = port.startSearch(30_000)
        val peer = TransportPeerId("2a".repeat(32))
        assertEquals(NearbyHostDiscoveryEvent.Discovered(NearbyHost(peer, "192.0.2.1:1234")), stream.next())
        assertEquals(NearbyHostDiscoveryEvent.Expired(peer), stream.next())
        assertNull(stream.next())
        stream.close()
        assertEquals(listOf("shutdown", "release"), lifecycle)
        val releases = listOf(invalid.releases, invalid.peer.releases, valid.releases, valid.peer.releases, expired.releases)
        assertEquals(listOf(1, 1, 1, 1, 1), releases)
    }
}
