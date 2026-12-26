package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.NearbyJoinWire
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequester
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequesterDialer
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import java.security.SecureRandom
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private class IrohNearbyRequester(
    private val connect: suspend (EndpointAddr, ByteArray) -> Connection,
    private val selectedAddress: EndpointAddr,
    private val selectedHost: JoinNodeId,
    private val timeout: Duration = DIAL_TIMEOUT,
) : NearbyRequesterDialer {
    override suspend fun dial(host: JoinNodeId): JoinChannel {
        require(host == selectedHost) { "selected nearby address names another host" }
        val connection = withTimeoutOrNull(timeout) { connect(selectedAddress, NearbyJoinWire.PROTOCOL.encodeToByteArray()) }
            ?: error("nearby join dial timed out")
        return IrohJoinChannel.dialled(connection)
    }

    companion object {
        val DIAL_TIMEOUT: Duration = 10.seconds
    }
}

fun nearbyRequester(ports: PairingPorts, host: NearbyHost): NearbyRequester {
    val selectedHost = checkNotNull(JoinNodeId.parse(host.peer.value)) { "nearby host has no node id" }
    val directAddress = host.dialAddress.trim()
    require(DIRECT_ADDRESS.matches(directAddress)) { "nearby host must provide one direct host:port address" }
    val selected = EndpointAddr(EndpointId.fromBytes(selectedHost.bytes()), null, listOf(directAddress))
    val savedAddress = "${selectedHost.hex}@$directAddress"
    val random = SecureRandom()
    return NearbyRequester(
        dialer = NearbyRequesterDialer { requested ->
            require(requested == selectedHost) { "nearby requester may dial only its selected host" }
            val endpoint = Endpoint.bind(
                EndpointOptions(
                    preset = presetMinimal(),
                    relayMode = RelayMode.disabled(),
                    secretKey = ports.loadIdentityKey(),
                ),
            )
            val channel = runCatching { IrohNearbyRequester(endpoint::connect, selected, selectedHost).dial(requested) }
                .getOrElse { error ->
                    endpoint.releaseRequesterEndpoint()
                    throw error
                }
            EndpointOwningJoinChannel(channel, endpoint)
        },
        saveHost = { paired ->
            check(paired == selectedHost)
            ports.hostStore.saveAndActivate(PairedHost(paired.hex, savedAddress))
        },
        self = {
            checkNotNull(JoinNodeId.parse(IrohNodeIdentity.nodeIdHexFromSecretBytes(ports.loadIdentityKey()))) {
                "persistent identity has no node id"
            }
        },
        displayName = ports.deviceName,
        randomBytes = { size -> ByteArray(size).also(random::nextBytes) },
        nowSec = { ports.nowMs() / 1_000L },
    )
}

private class EndpointOwningJoinChannel(
    private val delegate: JoinChannel,
    private val endpoint: Endpoint,
) : JoinChannel by delegate {
    override suspend fun close() {
        try {
            delegate.close()
        } finally {
            endpoint.releaseRequesterEndpoint()
        }
    }
}

private suspend fun Endpoint.releaseRequesterEndpoint() = withContext(NonCancellable) {
    try {
        shutdown()
    } finally {
        destroy()
    }
}

private val DIRECT_ADDRESS = Regex("^[^\\s/@,]+:\\d{1,5}$")
