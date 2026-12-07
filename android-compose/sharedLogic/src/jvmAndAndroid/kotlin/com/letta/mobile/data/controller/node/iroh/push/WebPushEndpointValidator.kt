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
        if (url.length > MAX_ENDPOINT_LENGTH || url.any { it <= ' ' || it >= '\u007f' }) return null
        val uri = parseUri(url) ?: return null
        return uri.takeIf { hasValidOrigin(it) }
    }

    private fun lookup(host: String): List<InetAddress> = try {
        resolve(host.removeSurrounding("[", "]"))
    } catch (_: UnknownHostException) {
        emptyList()
    }

    private fun hasValidOrigin(uri: URI): Boolean {
        val host = uri.host?.lowercase() ?: return false
        if (uri.scheme != "https" || uri.rawUserInfo != null || uri.rawFragment != null) return false
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith('.') || '%' in host) return false
        return uri.port == -1 || uri.port in 1..65535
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
        isPrivateV4(a, b) -> allowPrivate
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

private fun isPrivateV4(a: Int, b: Int): Boolean = when (a) {
    10 -> true
    172 -> b in 16..31
    192 -> b == 168
    else -> false
}

private fun publicV6(bytes: List<Int>, allowPrivate: Boolean): Boolean {
    val (a, b, c) = bytes
    return when {
        a in 0xfc..0xfd -> allowPrivate
        a !in 0x20..0x3f -> false
        a == 0x20 && b == 0x01 && c < 2 -> false // IETF protocol assignments, including Teredo
        a == 0x20 && b == 0x01 && c == 0x0d && bytes[3] == 0xb8 -> false // documentation
        a == 0x20 && b == 0x02 -> false // 6to4
        a == 0x3f && b == 0xff -> false // documentation
        else -> true
    }
}
