package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.transport.http.JvmHttpClients
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.ByteArrayContent
import java.net.IDN

/** Only the numeric dial address is changed. The original authority remains the VAPID, TLS and HTTP identity. */
internal class PinnedWebPushRequest(resolved: ResolvedWebPushEndpoint) {
    val originUrl = resolved.uri.toString()
    val vapidAudience = buildString {
        append("https://")
        append(IDN.toUnicode(resolved.uri.host.lowercase()))
        val port = resolved.uri.port
        if (port > 0 && port != 443) append(':').append(port)
    }
    val serverName = resolved.uri.host.removeSurrounding("[", "]")
    val authority = resolved.uri.rawAuthority
    val connectionUrl: String = buildString {
        val address = resolved.addresses.first()
        append("https://")
        append(if (':' in address) "[$address]" else address)
        if (resolved.uri.port != -1) append(':').append(resolved.uri.port)
        append(resolved.uri.rawPath.ifEmpty { "/" })
        resolved.uri.rawQuery?.let { append('?').append(it) }
    }
}

internal fun interface PinnedWebPushTransport {
    suspend fun post(request: PinnedWebPushRequest, headers: Map<String, String>, body: ByteArray): Int
}

internal class CioPinnedWebPushTransport(
    private val hasProxy: (String) -> Boolean = JvmHttpClients::hasConfiguredProxy,
    private val send: PinnedWebPushTransport = PinnedWebPushTransport(::postWithCio),
) : PinnedWebPushTransport {
    // CIO would address a proxy by the numeric authority, so this transport requires a direct route.
    fun allowsRoute(request: PinnedWebPushRequest): Boolean =
        !hasProxy(request.originUrl) && !hasProxy(request.connectionUrl)

    override suspend fun post(request: PinnedWebPushRequest, headers: Map<String, String>, body: ByteArray): Int {
        if (!allowsRoute(request)) throw UnsupportedWebPushProxy()
        return send.post(request, headers, body)
    }
}

internal class UnsupportedWebPushProxy : IllegalStateException()

private suspend fun postWithCio(request: PinnedWebPushRequest, headers: Map<String, String>, body: ByteArray): Int =
    JvmHttpClients.create(request.originUrl) {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = WEB_PUSH_TIMEOUT_MS
            connectTimeoutMillis = WEB_PUSH_TIMEOUT_MS
            socketTimeoutMillis = WEB_PUSH_TIMEOUT_MS
        }
        engine {
            if (proxy != null) throw UnsupportedWebPushProxy()
            https.serverName = request.serverName
            https.trustManager = pushEndpointTrustManager(request.serverName, https.build().trustManager)
        }
    }.use { client ->
        client.preparePost(request.connectionUrl) {
            header(HttpHeaders.Host, request.authority)
            headers.forEach { (name, value) -> if (name != HttpHeaders.ContentType) header(name, value) }
            setBody(ByteArrayContent(body, ContentType.Application.OctetStream))
        }.execute { response -> response.status.value }
    }

private const val WEB_PUSH_TIMEOUT_MS = 10_000L
