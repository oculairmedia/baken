package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.transport.http.JvmHttpClients
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.ByteArrayContent
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers

internal suspend fun probeTcpConnection(request: PinnedWebPushRequest) {
    SelectorManager(Dispatchers.IO).use { selector ->
        aSocket(selector).tcp().connect(request.address, request.port).close()
    }
}

internal suspend fun postWithCio(request: PinnedWebPushRequest, headers: Map<String, String>, body: ByteArray): Int {
    return JvmHttpClients.create(request.originUrl) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = if (request.hasNextAddress) FALLBACK_CONNECT_TIMEOUT_MS else WEB_PUSH_TIMEOUT_MS
            socketTimeoutMillis = WEB_PUSH_TIMEOUT_MS
        }
        engine {
            if (proxy != null) throw UnsupportedWebPushProxy()
            endpoint.connectAttempts = 1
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
}
