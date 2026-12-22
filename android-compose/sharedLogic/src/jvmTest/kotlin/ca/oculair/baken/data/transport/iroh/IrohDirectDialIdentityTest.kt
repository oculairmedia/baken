package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.runtime.FakeAppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerConnectionState
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointTicket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class IrohDirectDialIdentityTest {
    @Test
    fun fullTicketExposesHostIdentity() = runTest {
        val address = EndpointAddr(EndpointId.fromBytes(ByteArray(32) { 0x11 }), null, listOf(DIRECT_ADDRESS))
        val ticket = EndpointTicket.fromAddr(address).toString()
        assertEquals(ENDPOINT_ID, directHostIdentity("iroh://$ticket", ticket))
    }

    @Test
    fun shortAddressExposesHostIdentity() = runTest {
        val shortAddress = "$ENDPOINT_ID@$DIRECT_ADDRESS"
        assertEquals(ENDPOINT_ID, directHostIdentity("iroh://$shortAddress", shortAddress))
    }

    @Test
    fun nonIrohDirectDialKeepsItsUrl() = runTest {
        val url = "ws://127.0.0.1:8765"
        assertEquals(null, directHostIdentity(url, url))
    }

    private suspend fun TestScope.directHostIdentity(url: String, expectedTicket: String): String? {
        val transport = IrohChannelTransport(
            scope = backgroundScope,
            livenessProbeIntervalMs = 0,
            directDialer = {
                DirectAppServerDial(
                    client = FakeAppServerClient(),
                    connectionState = MutableStateFlow(AppServerConnectionState.Ready),
                    streamFrames = emptyFlow(),
                    hostCapabilities = emptySet(),
                    adminRpc = { _, _, _ -> error("Unexpected RPC") },
                    close = {},
                )
            },
        )
        try {
            transport.connect(url, "", "test-device", "test")
            val handle = assertNotNull(transport.readyHandle.first())
            assertEquals(expectedTicket, handle.ticket)
            assertEquals(url, handle.config.baseShimUrl)
            return transport.hostNodeId
        } finally {
            transport.close()
        }
    }

    private companion object {
        val ENDPOINT_ID = "11".repeat(32)
        const val DIRECT_ADDRESS = "127.0.0.1:8765"
    }
}
