package com.letta.mobile.data.node

import com.letta.mobile.data.transport.appserver.applyAppServerDefaults
import com.letta.mobile.data.transport.http.JvmHttpClients
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets

/**
 * The JVM's App Server HTTP clients: [JvmHttpClients] (the operating system's trust store) with the
 * App Server frame limits and permessage-deflate. A client with a request timeout also bounds its
 * connect at 30 seconds and its socket at the request timeout. The App Server a node reaches is its
 * own, on loopback, so no proxy applies.
 */
object JvmAppServerHttpClients : AppServerHttpClients {
    private const val CONNECT_TIMEOUT_MS = 30_000L

    override fun create(requestTimeoutMs: Long?): HttpClient = JvmHttpClients.create {
        install(WebSockets) { applyAppServerDefaults() }
        if (requestTimeoutMs != null) {
            install(HttpTimeout) {
                this.requestTimeoutMillis = requestTimeoutMs
                this.connectTimeoutMillis = CONNECT_TIMEOUT_MS
                this.socketTimeoutMillis = requestTimeoutMs
            }
        }
    }
}
