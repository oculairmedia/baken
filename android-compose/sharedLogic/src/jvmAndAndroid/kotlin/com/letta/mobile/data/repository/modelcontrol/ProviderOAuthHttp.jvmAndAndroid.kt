package com.letta.mobile.data.repository.modelcontrol

import com.letta.mobile.data.transport.http.platformCioHttpClient
import io.ktor.client.plugins.HttpTimeout

/**
 * Uses the token endpoint's proxy policy without adding default headers,
 * a logging plugin, or Letta credentials.
 */
private val signInHttp = ProviderOAuthHttp { url, body ->
    platformCioHttpClient(url) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = SIGN_IN_REQUEST_TIMEOUT_MS
            connectTimeoutMillis = SIGN_IN_REQUEST_TIMEOUT_MS
        }
    }.use { client -> KtorProviderOAuthHttp(client).post(url, body) }
}

private const val SIGN_IN_REQUEST_TIMEOUT_MS = 30_000L

actual fun defaultProviderOAuthHttp(): ProviderOAuthHttp? = signInHttp
