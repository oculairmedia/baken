package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.data.controller.node.FakeAppServerController
import com.letta.mobile.data.controller.node.IrohRelayConfig
import com.letta.mobile.data.controller.node.iroh.IrohEndpointBinding
import com.letta.mobile.data.controller.node.iroh.IrohNodeEndpoint
import com.letta.mobile.data.controller.node.iroh.IrohNodeProtocolHandler
import com.letta.mobile.data.controller.node.iroh.auth.IrohAuthPolicy
import com.letta.mobile.data.node.serveIrohCarrierLink
import com.letta.mobile.data.pairing.join.JOIN_ALPN
import com.letta.mobile.data.pairing.join.JoinChannel
import com.letta.mobile.data.pairing.join.JoinListener
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinTransportContract
import computer.iroh.Connection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * The Iroh join transport meets [JoinTransportContract] over two real endpoints on this machine (relays off,
 * so the host dials the browser endpoint's direct addresses): the host's [HostJoinProtocol] lets it dial
 * [JOIN_ALPN], [IrohJoinDialer] opens the stream, and the browser side accepts it as [IrohJoinChannel].
 * The browser in production is the wasm listener (native/iroh-wasm/src/join.rs) on the same ALPN and framing.
 */
class IrohJoinTransportContractTest : JoinTransportContract() {
    override fun run(block: suspend () -> Unit) = runBlocking { withTimeout(TEST_TIMEOUT) { block() } }

    override suspend fun rig(): Rig {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val accepted = Channel<JoinChannel>(Channel.UNLIMITED)
        val browserEndpoint = endpoint(scope, BrowserJoinProtocol(accepted))
        val hostEndpoint = endpoint(scope, HostJoinProtocol)
        browserEndpoint.create()
        hostEndpoint.create()
        // create() only binds; accepting incoming connections (and handing join dials to the protocol) is
        // start()'s accept loop, so the stand-in browser must be started or the host's dial is never accepted.
        browserEndpoint.start(FakeAppServerController())
        val listener = object : JoinListener {
            override val self = checkNotNull(JoinNodeId.parse(browserEndpoint.nodeIdHex()))

            override suspend fun accept(): JoinChannel = accepted.receive()

            override suspend fun close() {
                accepted.close()
            }
        }
        val dialer = IrohJoinDialer(hostEndpoint::connect, addressOf = { browserEndpoint.addr() })
        return Rig(checkNotNull(JoinNodeId.parse(hostEndpoint.nodeIdHex())), listener, dialer) {
            listener.close()
            hostEndpoint.shutdown()
            browserEndpoint.shutdown()
            scope.cancel()
        }
    }

    private fun endpoint(scope: CoroutineScope, protocol: IrohNodeProtocolHandler) = IrohNodeEndpoint(
        appServerLinks = ::serveIrohCarrierLink,
        scope = scope,
        binding = IrohEndpointBinding(relayConfig = IrohRelayConfig.Disabled),
        authPolicy = IrohAuthPolicy.PairedPeersOnly,
        protocolHandlers = listOf(protocol),
    )

    /** A stand-in for the browser's wasm listener: accepts join dials and hands each over as a channel. */
    private class BrowserJoinProtocol(private val accepted: Channel<JoinChannel>) : IrohNodeProtocolHandler {
        override val alpn: ByteArray = JOIN_ALPN

        override fun authorize(remoteEndpointId: TransportPeerId): Boolean = true

        override suspend fun accept(connection: Connection, remoteEndpointId: TransportPeerId) {
            val done = CompletableDeferred<Unit>()
            val channel = IrohJoinChannel.accepted(connection)
            accepted.send(
                object : JoinChannel by channel {
                    override suspend fun close() {
                        channel.close()
                        done.complete(Unit)
                    }
                },
            )
            done.await()
        }
    }

    private companion object {
        val TEST_TIMEOUT = 30.seconds
    }
}
