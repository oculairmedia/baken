package ca.oculair.baken.data.repository.modelcontrol

import ca.oculair.baken.data.transport.http.platformCioHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIOEngineConfig
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Uses the token endpoint's proxy policy without adding default headers,
 * a logging plugin, or Letta credentials.
 */
internal fun platformProviderOAuthHttp(
    ioDispatcher: CoroutineDispatcher,
    openClient: (String, HttpClientConfig<CIOEngineConfig>.() -> Unit) -> HttpClient = ::platformCioHttpClient,
): ProviderOAuthHttp = ProviderOAuthHttp { url, body ->
    withContext(ioDispatcher) {
        openClient(url) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = SIGN_IN_REQUEST_TIMEOUT_MS
                connectTimeoutMillis = SIGN_IN_REQUEST_TIMEOUT_MS
            }
        }.use { client ->
            ensureActive()
            KtorProviderOAuthHttp(client).post(url, body)
        }
    }
}

private val signInHttp = platformProviderOAuthHttp(Dispatchers.IO)

private const val SIGN_IN_REQUEST_TIMEOUT_MS = 30_000L

internal actual fun defaultProviderOAuthHttp(): ProviderOAuthHttp? = signInHttp
