package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.transport.http.JvmHttpClients
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface PinnedWebPushTransport {
    suspend fun post(request: PinnedWebPushRequest, headers: Map<String, String>, body: ByteArray): Int
}

internal class CioPinnedWebPushTransport(
    private val hasProxy: (String) -> Boolean = JvmHttpClients::hasConfiguredProxy,
    private val probe: suspend (PinnedWebPushRequest) -> Unit = ::probeTcpConnection,
    private val send: PinnedWebPushTransport = PinnedWebPushTransport(::postWithCio),
) : PinnedWebPushTransport {
    // CIO would address a proxy by the numeric authority, so this transport requires a direct route.
    fun allowsRoute(request: PinnedWebPushRequest): Boolean =
        !hasProxy(request.originUrl) && !hasProxy(request.connectionUrl)

    override suspend fun post(request: PinnedWebPushRequest, headers: Map<String, String>, body: ByteArray): Int =
        withTimeoutOrNull(WEB_PUSH_TIMEOUT_MS) { postToValidatedAddresses(request, headers, body) }
            ?: throw SocketTimeoutException("Web Push delivery deadline exceeded")

    private suspend fun postToValidatedAddresses(
        request: PinnedWebPushRequest,
        headers: Map<String, String>,
        body: ByteArray,
    ): Int {
        var attempt = request
        while (true) {
            currentCoroutineContext().ensureActive()
            postToAddress(attempt, headers, body)?.let { return it }
            attempt = attempt.nextAddress()
        }
    }

    private suspend fun postToAddress(
        request: PinnedWebPushRequest,
        headers: Map<String, String>,
        body: ByteArray,
    ): Int? {
        if (!allowsRoute(request)) throw UnsupportedWebPushProxy()
        if (request.hasNextAddress && !canConnect(request)) return null
        return postOrSkipUnreachableAddress(request, headers, body)
    }

    private suspend fun postOrSkipUnreachableAddress(
        request: PinnedWebPushRequest,
        headers: Map<String, String>,
        body: ByteArray,
    ): Int? = try {
        send.post(request, headers, body)
    } catch (failure: IOException) {
        // CIO's TCP-only timeout is a JVM ConnectException. Generic errors after the
        // actual request starts could be reads or writes, so only typed dial errors retry.
        val connectFailed = failure is ConnectException || failure is NoRouteToHostException
        if (!connectFailed || !request.hasNextAddress) throw failure
        null
    }

    // A non-final candidate costs an extra TCP handshake if reachable. This checks the numeric route
    // without TLS or HTTP, so even an untyped socket error can advance safely before any body is sent.
    private suspend fun canConnect(request: PinnedWebPushRequest): Boolean = try {
        withTimeoutOrNull(FALLBACK_CONNECT_TIMEOUT_MS) {
            probe(request)
            true
        } ?: false
    } catch (_: IOException) {
        false
    }
}

internal class UnsupportedWebPushProxy : IllegalStateException()

internal const val WEB_PUSH_TIMEOUT_MS = 10_000L
internal const val FALLBACK_CONNECT_TIMEOUT_MS = 3_000L
