package ca.oculair.baken.cli.commands

import java.net.Inet6Address
import java.net.InetAddress

private const val MAX_ANNOUNCEMENTS = 8
private const val MAX_UDP_PORT = 65535
private val ipv6Characters = Regex("[a-fA-F0-9:.]+")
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
    requireUnicastLiteral(host, bracketed = value.startsWith('['))
    return if (':' in host) "[$host]:$port" else "$host:$port"
}

private fun requireUnicastLiteral(host: String, bracketed: Boolean) {
    val ipv6 = ':' in host
    require(if (ipv6) ipv6Characters.matches(host) else isBindIpv4(host) && !bracketed)
    val address = literalAddress(host)
    require(!ipv6 || address is Inet6Address)
    require(!address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress)
}

/** [host] holds only address characters here, so this never asks a name server. */
private fun literalAddress(host: String): InetAddress = try {
    InetAddress.getByName(host)
} catch (invalid: java.net.UnknownHostException) {
    throw IllegalArgumentException("Invalid IP literal", invalid)
}
