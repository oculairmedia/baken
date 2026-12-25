package ca.oculair.baken.cli.commands

import java.net.Inet6Address
import java.net.InetAddress

private const val MAX_ANNOUNCEMENTS = 8
private const val MAX_UDP_PORT = 65535
private val socketLiteral = Regex("""(?:\[([a-fA-F0-9:.]+)]|([0-9.]+))(?::([0-9]+))?""")

internal fun announcedSockets(values: List<String>, defaultPort: String): List<String> {
    val entries = values.flatMap { it.split(',') }
    require(entries.size <= MAX_ANNOUNCEMENTS)
    return entries.map { parseSocket(it.trim(), defaultPort) }
}

private fun parseSocket(value: String, defaultPort: String): String {
    val match = socketLiteral.matchEntire(value)
    val host = match?.groupValues?.let { it[1].ifEmpty { it[2] } } ?: value
    val port = (match?.groups?.get(3)?.value ?: defaultPort).toInt()
    require(port in 1..MAX_UDP_PORT)
    val ipv6 = ':' in host
    require(if (ipv6) Regex("[a-fA-F0-9:.]+").matches(host) else isBindIpv4(host) && !value.startsWith('['))
    val address = try {
        InetAddress.getByName(host)
    } catch (invalid: java.net.UnknownHostException) {
        throw IllegalArgumentException("Invalid IP literal", invalid)
    }
    require(!ipv6 || address is Inet6Address)
    require(!address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress)
    return if (ipv6) "[$host]:$port" else "$host:$port"
}
