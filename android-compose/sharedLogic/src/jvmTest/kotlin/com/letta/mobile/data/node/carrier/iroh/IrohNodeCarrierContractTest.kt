package com.letta.mobile.data.node.carrier.iroh

import com.letta.mobile.data.node.carrier.NodeCarrierContractSuite
import com.letta.mobile.data.node.carrier.NodeCarrierEndpoint
import com.letta.mobile.data.node.carrier.NodeCarrierHarness
import com.letta.mobile.data.transport.iroh.bindLoopbackEndpoint
import com.letta.mobile.data.transport.iroh.release
import computer.iroh.Endpoint
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.abort

/**
 * The node-carrier contract against the Iroh carrier, over two Iroh endpoints on 127.0.0.1: the suite's scripted node
 * behind [serveIrohNodePeer] on one, [IrohNodeCarrier] dialling from the other. Both bind the loopback interface with
 * relays disabled and no address lookup, and the carrier dials the node's loopback socket, so the suite needs nothing
 * beyond this machine and runs in the default `:sharedLogic:jvmTest`.
 */
class IrohNodeCarrierContractTest : NodeCarrierContractSuite() {
    /**
     * Skipped, not passed: every way a test can end an Iroh connection is an application close (closing a connection or
     * the endpoint sends CONNECTION_CLOSE with a code), never a silent loss. A real loss needs the network cut under
     * QUIC until its idle timeout, which the Iroh binding gives a test no control over.
     */
    @Test
    override fun aTransportLossIsLost() {
        abort<Unit>("the Iroh carrier's transport cannot be dropped silently from a test")
    }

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
                // No sever: see aTransportLossIsLost.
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
