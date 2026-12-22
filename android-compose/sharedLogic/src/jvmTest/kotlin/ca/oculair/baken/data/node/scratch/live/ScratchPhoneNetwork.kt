package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.transport.iroh.awaitDirectAddresses
import ca.oculair.baken.data.transport.iroh.release
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.EndpointTicket
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal val SCRATCH_PHONE_ID = Regex("[0-9a-f]{64}")

internal class ScratchPhoneNetwork private constructor(val bind: String, val publicId: String?) {
    val signedInvites get() = publicId == null
    fun checkTicket(ticket: String) {
        val addr = EndpointTicket.fromString(ticket).endpointAddr()
        check(addr.relayUrl() == null)
        val direct = addr.directAddresses()
        check(direct.any { it.substringBeforeLast(':') == bind } && direct.all {
            it.substringBeforeLast(':') in setOf(bind, "127.0.0.1", "[::1]")
        }) { "Scratch shell did not advertise the requested interface plus only loopback" }
    }

    suspend fun endpoint(key: ByteArray): Endpoint {
        val endpoint = Endpoint.bind(EndpointOptions(
            preset = presetMinimal(), bindAddr = "$bind:0", secretKey = key, relayMode = RelayMode.disabled(),
        ))
        try {
            awaitDirectAddresses(endpoint)
            return endpoint
        } catch (error: Throwable) {
            withContext(NonCancellable) { endpoint.release() }
            throw error
        }
    }

    companion object {
        fun loopback(): ScratchPhoneNetwork {
            val active = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }
            check(active.isNotEmpty() && active.all { it.isLoopback }) { "Verification requires loopback only" }
            return ScratchPhoneNetwork("127.0.0.1", null)
        }

        fun isolatedLan(bind: String, publicId: String?): ScratchPhoneNetwork {
            require(publicId == null || publicId.matches(SCRATCH_PHONE_ID)) {
                "Supply only a lowercase 64-hex disposable client public Iroh ID"
            }
            val addresses = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterNot { it.isLinkLocalAddress }
            // The native cores, unlike their shell endpoints, require wildcard binds. Refuse a shared/routed host.
            val address = addresses.singleOrNull()
            require(address is Inet4Address && address.isSiteLocalAddress && address.hostAddress == bind) {
                "Use an isolated Linux VM/namespace with exactly one non-loopback RFC1918 address"
            }
            val routes = File("/proc/net/route").readLines().drop(1).map { it.trim().split(Regex("\\s+")) }
            require(routes.none { it.getOrNull(1) == "00000000" } &&
                routes.all { it.getOrNull(2) == "00000000" }) { "Scratch LAN must have no IPv4 gateway" }
            return ScratchPhoneNetwork(bind, publicId)
        }
    }
}
