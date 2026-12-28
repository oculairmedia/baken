package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.node.control.remote.HolderOrigin
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHost
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.transport.identity.TransportPeerId
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HolderOriginLifetimeTest {
    private val confirmations = ConfirmedHostSession()
    private val host = ConfirmedHost(TransportPeerId("a".repeat(64)), "host")

    @Test
    fun closedRouteCanRecomposeButCannotSeeReplacementReceipts() = runBlocking {
        val transport = IrohChannelTransport()
        fun origin(handle: IrohConnectionHandle) =
            HolderOrigin(transport, handle, confirmations, AgentId("agent"), ConversationId("conversation"))
        try {
            val old = open()
            try {
                assertEquals(host, origin(old).receipts.first()[host.nodeId])
            } finally {
                old.close("lost")
            }
            val stale = origin(old)
            val current = open()
            try {
                assertTrue(stale.receipts.first().isEmpty())
                assertEquals(host, origin(current).receipts.first()[host.nodeId])
            } finally {
                current.close("done")
            }
        } finally {
            transport.close()
        }
    }

    private suspend fun open(): IrohConnectionHandle {
        val endpoint = Endpoint.bind(EndpointOptions(relayMode = RelayMode.disabled()))
        val signer = TransportPeerId(IrohDiagnostics.endpointIdHex(endpoint.id()))
        val attempt = confirmations.begin(host.nodeId)
        check(attempt.owns(signer, signer) && attempt.confirm(host))
        val config = IrohConnectConfig("host", "", "device", "test")
        return IrohConnectionHandle(config, "ticket", signer.value, close = {
            endpoint.shutdown()
            endpoint.close()
        }).also { handle ->
            handle.pairedEndpoint = BoundEndpoint(endpoint) to MutableStateFlow<(() -> String?)?>({ host.nodeId.value })
        }
    }
}
