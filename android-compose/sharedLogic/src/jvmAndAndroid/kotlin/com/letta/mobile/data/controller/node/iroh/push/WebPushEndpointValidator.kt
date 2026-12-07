package com.letta.mobile.data.controller.node.iroh.push

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException

/** Resolves and validates a distributor. Senders must connect using this exact DNS answer. */
class WebPushEndpointValidator(
    allowHosts: Set<String> = emptySet(),
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) {
    private val lanHosts = allowHosts.map(String::lowercase).toSet()

    /** Validates the full answer, refusing mixed public and forbidden addresses. */
    internal fun resolveEndpoint(url: String): ResolvedWebPushEndpoint? {
        val uri = endpointUri(url) ?: return null
        val host = uri.host.lowercase()
        val allowPrivate = host in lanHosts
        if (!allowPrivate && !PUBLIC_DNS_NAME.matches(host)) return null
        val answers = lookup(host)
        if (answers.isEmpty() || answers.any { !it.isAllowed(allowPrivate) }) return null
        return ResolvedWebPushEndpoint(uri, answers.map(InetAddress::getHostAddress).distinct())
    }

    private fun endpointUri(url: String): URI? {
        if (url.length > MAX_ENDPOINT_LENGTH) return null
        if (url.any { it <= ' ' || it >= '\u007f' }) return null
        return parseUri(url)?.takeIf(::hasValidOrigin)
    }

    private fun lookup(host: String): List<InetAddress> = try {
        resolve(host.removeSurrounding("[", "]"))
    } catch (_: UnknownHostException) {
        emptyList()
    }

    private fun hasValidOrigin(uri: URI): Boolean {
        val host = uri.host?.lowercase() ?: return false
        return uri.hasHttpsAuthority() && host.isUnambiguousEndpointHost()
    }

    private companion object {
        const val MAX_ENDPOINT_LENGTH = 2048
        val PUBLIC_DNS_NAME = Regex("(?:[a-z0-9-]+\\.)+[a-z][a-z0-9-]*")
    }
}

private fun parseUri(url: String): URI? = try {
    URI(url)
} catch (_: URISyntaxException) {
    null
}

private fun URI.hasHttpsAuthority(): Boolean {
    if (!"https".equals(scheme, ignoreCase = true)) return false
    if (rawUserInfo != null || rawFragment != null) return false
    return port == -1 || port in 1..65535
}

private fun String.isUnambiguousEndpointHost(): Boolean {
    if (this == "localhost" || endsWith(".localhost")) return false
    return !endsWith('.') && '%' !in this
}

internal class ResolvedWebPushEndpoint(val uri: URI, val addresses: List<String>)

/** Public unicast, or RFC 1918 / ULA for an explicitly configured host. */
private fun InetAddress.isAllowed(allowPrivate: Boolean): Boolean {
    if (isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isMulticastAddress) return false
    val bytes = address.map { it.toInt() and 0xff }
    return when (bytes.size) {
        4 -> publicV4(bytes, allowPrivate)
        16 -> publicV6(bytes, allowPrivate)
        else -> false
    }
}

private fun publicV4(bytes: List<Int>, allowPrivate: Boolean): Boolean {
    val (a, b, c) = bytes
    return when {
        bytes.isPrivateV4() -> allowPrivate
        a == 0 || a == 127 || a >= 224 -> false
        a == 100 && b in 64..127 -> false
        a == 169 && b == 254 -> false
        a == 198 && b in 18..19 -> false
        Triple(a, b, c) in reservedV4Prefixes -> false
        else -> true
    }
}

// Special-purpose /24 prefixes from the IANA IPv4 Special-Purpose Address Registry.
private val reservedV4Prefixes = setOf(
    Triple(192, 0, 0),
    Triple(192, 0, 2),
    Triple(192, 88, 99),
    Triple(198, 51, 100),
    Triple(203, 0, 113),
)

private fun List<Int>.isPrivateV4(): Boolean {
    val (a, b) = this
    return when (a) {
        10 -> true
        172 -> b in 16..31
        192 -> b == 168
        else -> false
    }
}

private fun publicV6(bytes: List<Int>, allowPrivate: Boolean): Boolean {
    val a = bytes.first()
    if (a in 0xfc..0xfd) return allowPrivate
    if (a !in 0x20..0x3f) return false
    return !bytes.isV6ProtocolAssignment() && !bytes.isV6Documentation()
}

private fun List<Int>.isV6ProtocolAssignment(): Boolean {
    val (a, b, c) = this
    if (a != 0x20) return false
    return when (b) {
        0x01 -> c < 2 // IETF protocol assignments, including Teredo.
        0x02 -> true // 6to4.
        else -> false
    }
}

private fun List<Int>.isV6Documentation(): Boolean {
    val (a, b, c) = this
    return when (a) {
        0x20 -> b == 0x01 && c == 0x0d && this[3] == 0xb8
        0x3f -> b == 0xff
        else -> false
    }
}
