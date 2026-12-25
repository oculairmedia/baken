package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.controller.node.iroh.announceExternal
import ca.oculair.baken.data.controller.node.iroh.candidateWarning
import ca.oculair.baken.data.node.NodeEndpointConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class IrohNodeEndpointAnnouncementTest {
    @Test
    fun defaultConfigUnchanged() {
        assertEquals(NodeEndpointConfig("0.0.0.0:0"), NodeEndpointConfig("0.0.0.0:0", announce = emptyList()))
    }

    @Test
    fun warnsOnlyOnChangedOverflow() {
        val warns = candidateWarning()
        val addresses = List(33) { "192.0.2.${it + 1}:123" }
        assertFalse(warns(addresses.take(32)))
        assertTrue(warns(addresses))
        assertFalse(warns(addresses.reversed()))
        assertTrue(warns(addresses.drop(1) + "192.0.2.34:123"))
    }

    @Test
    fun realEndpointAdvertisesExtraSocket() = runBlocking {
        val endpoint = bindLoopbackEndpoint()
        val socket = "192.0.2.1:4501"
        try {
            announceExternal(listOf("invalid", socket), endpoint::addExternalAddr)
            withTimeout(10.seconds) {
                while (socket !in endpoint.addr().directAddresses()) delay(50.milliseconds)
            }
            assertTrue(socket in endpoint.addr().directAddresses())
        } finally {
            endpoint.release()
        }
    }
}
