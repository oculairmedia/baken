package ca.oculair.baken.data.controller.node.iroh.servicecredentials

/** Joined desktop only: plain HTTP sends the key unencrypted across this network. */
internal fun permitsJoinedGateway(baseUrl: String): Boolean {
    val uri = ServiceAddress.parse(baseUrl) ?: return false
    return uri.scheme == ServiceAddress.HTTPS || ServiceAddress.isLoopback(uri.host) || isPrivate(uri.host)
}

private fun isPrivate(host: String): Boolean {
    // URI has already validated the bracketed IPv6 literal. Exclude scope identifiers.
    if (host.startsWith("[")) return '%' !in host && ULA.containsMatchIn(host)
    val octets = ServiceAddress.ipv4Octets(host) ?: return false
    return when (octets.first()) {
        10 -> true
        172 -> octets[1] in 16..31
        192 -> octets[1] == 168
        else -> false
    }
}

private val ULA = Regex("""^\[f[cd][0-9a-f]{2}:""", RegexOption.IGNORE_CASE)

