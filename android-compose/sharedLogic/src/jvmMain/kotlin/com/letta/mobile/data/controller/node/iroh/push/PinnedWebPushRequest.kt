package com.letta.mobile.data.controller.node.iroh.push

import java.net.IDN

/** The numeric dial address can change. The original authority remains the VAPID, TLS and HTTP identity. */
internal class PinnedWebPushRequest(
    private val resolved: ResolvedWebPushEndpoint,
    private val addressIndex: Int = 0,
) {
    val originUrl = resolved.uri.toString()
    val vapidAudience = buildVapidAudience()
    val serverName = resolved.uri.host.removeSurrounding("[", "]")
    val authority = resolved.uri.rawAuthority
    val address: String get() = resolved.addresses[addressIndex]
    val port: Int get() = resolved.uri.port.takeIf { it != -1 } ?: 443
    val connectionUrl: String = buildConnectionUrl()

    private fun buildVapidAudience(): String = buildString {
        append("https://")
        append(IDN.toUnicode(resolved.uri.host.lowercase()))
        val port = resolved.uri.port
        if (port > 0 && port != 443) append(':').append(port)
    }
    private fun buildConnectionUrl(): String = buildString {
        append("https://")
        append(if (':' in address) "[$address]" else address)
        if (resolved.uri.port != -1) append(':').append(resolved.uri.port)
        append(resolved.uri.rawPath.ifEmpty { "/" })
        resolved.uri.rawQuery?.let { append('?').append(it) }
    }

    val hasNextAddress: Boolean get() = addressIndex < resolved.addresses.lastIndex

    fun nextAddress(): PinnedWebPushRequest = PinnedWebPushRequest(resolved, addressIndex + 1)
}
