package com.letta.mobile.data.node.carrier.iroh

import com.letta.mobile.data.node.carrier.NodeCarrierContractSuite
import com.letta.mobile.data.node.carrier.NodeCarrierEndpoint
import com.letta.mobile.data.node.carrier.NodeCarrierHarness
import com.letta.mobile.data.transport.iroh.bindLoopbackEndpoint
import computer.iroh.Endpoint
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The node-carrier contract against the Iroh carrier, over two loopback Iroh endpoints: the suite's scripted node
 * behind [serveIrohNodePeer] on one, [IrohNodeCarrier] dialling from the other. Both bind with relays disabled and no
 * address lookup, and the carrier dials the node's loopback sockets, so the suite needs nothing beyond this machine and
 * runs in the default `:sharedLogic:jvmTest`.
 */
class IrohNodeCarrierContractTest : NodeCarrierContractSuite() {
    override fun harness(): NodeCarrierHarness = NodeCarrierHarness { acceptor, scope ->
        val node = IrohLoopbackNode.start(acceptor, scope)
        var shell: Endpoint? = null
        var started = false
        try {
            val bound = bindLoopbackEndpoint().also { shell = it }
            NodeCarrierEndpoint(
                carrier = IrohNodeCarrier(bound, scope, connectTimeout = DIAL_TIMEOUT),
                address = node.address(),
                unreachable = node.addressOfAnotherNode(),
                stop = {
                    bound.release()
                    node.stop()
                },
                // No sever: every way a test can end an Iroh connection is an application close (closing a connection
                // or the endpoint sends CONNECTION_CLOSE with a code), never a silent loss. A real loss needs the
                // network cut under QUIC until its idle timeout, which a loopback test cannot do quickly.
                sever = null,
            ).also { started = true }
        } finally {
            // A setup step that failed (a bind or an address that never came up) leaves nothing bound behind it.
            if (!started) {
                withContext(NonCancellable) {
                    shell?.release()
                    node.stop()
                }
            }
        }
    }

    private companion object {
        val DIAL_TIMEOUT = 5.seconds
    }
}
