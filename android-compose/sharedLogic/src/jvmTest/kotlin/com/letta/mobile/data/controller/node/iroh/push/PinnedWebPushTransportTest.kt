package com.letta.mobile.data.controller.node.iroh.push

import java.io.EOFException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

class PinnedWebPushTransportTest {
    @Test
    fun unroutableIpv6FallsBackToValidatedIpv4WithTheSameRequestIdentity() = runTest {
        val headers = mapOf("Authorization" to "vapid")
        val ciphertext = byteArrayOf(42)
        val urls = mutableListOf<String>()
        val transport = CioPinnedWebPushTransport(hasProxy = { false }, probe = {}) { request, actualHeaders, body ->
            urls += request.connectionUrl
            assertEquals("https://push.example.test:8443", request.vapidAudience)
            assertEquals("push.example.test", request.serverName)
            assertEquals("push.example.test:8443", request.authority)
            assertSame(headers, actualHeaders)
            assertSame(ciphertext, body)
            if (urls.size == 1) throw NoRouteToHostException()
            201
        }

        assertEquals(201, transport.post(request(), headers, ciphertext))
        assertEquals(
            listOf(
                "https://[2606:4700:0:0:0:0:0:1111]:8443/a%2Fb?token=x%2Fy",
                "https://8.8.4.4:8443/a%2Fb?token=x%2Fy",
            ),
            urls,
        )
    }

    @Test
    fun ordinarySocketErrorInTheIpv6ProbeSkipsThatAddressBeforeSending() = runTest {
        val probed = mutableListOf<String>()
        val posted = mutableListOf<String>()
        val transport = CioPinnedWebPushTransport(
            hasProxy = { false },
            probe = {
                probed += it.address
                throw SocketException()
            },
        ) { request, _, _ ->
            posted += request.address
            201
        }

        assertEquals(201, transport.post(request(), emptyMap(), byteArrayOf()))
        assertEquals(listOf("2606:4700:0:0:0:0:0:1111"), probed)
        assertEquals(listOf("8.8.4.4"), posted)
    }

    @Test
    fun connectFailuresExhaustOnlyTheValidatedAddresses() = runTest {
        val finalFailure = ConnectException("last validated address")
        var attempts = 0
        val transport = CioPinnedWebPushTransport(hasProxy = { false }, probe = {}) { _, _, _ ->
            if (++attempts == 1) throw NoRouteToHostException()
            throw finalFailure
        }

        val failure = assertFailsWith<ConnectException> { transport.post(request(), emptyMap(), byteArrayOf()) }
        assertEquals(finalFailure.message, failure.message)
        assertEquals(2, attempts)
    }

    @Test
    fun fallbackDoesNotRestartTheDeliveryDeadline() = runTest {
        var attempts = 0
        val transport = CioPinnedWebPushTransport(hasProxy = { false }, probe = {}) { _, _, _ ->
            if (++attempts == 1) {
                delay(3_000)
                throw ConnectException()
            }
            delay(8_000)
            201
        }

        assertFailsWith<SocketTimeoutException> { transport.post(request(), emptyMap(), byteArrayOf()) }
        assertEquals(10_000L, testScheduler.currentTime)
        assertEquals(2, attempts)
    }

    @Test
    fun tlsAndReadFailuresNeverAdvanceToAnotherAddress() = runTest {
        val failures = listOf(
            SSLHandshakeException("certificate rejected").apply { initCause(ConnectException()) },
            SocketTimeoutException(),
            EOFException(),
            SocketException(),
        )
        for (failure in failures) {
            var attempts = 0
            val transport = CioPinnedWebPushTransport(hasProxy = { false }, probe = {}) { _, _, _ ->
                attempts++
                throw failure
            }

            val actual = assertFailsWith<Exception> { transport.post(request(), emptyMap(), byteArrayOf()) }
            assertEquals(failure::class, actual::class)
            assertEquals(1, attempts)
        }
    }

    @Test
    fun callerCancellationNeverAdvancesToAnotherAddress() = runTest {
        var attempts = 0
        val transport = CioPinnedWebPushTransport(hasProxy = { false }, probe = {}) { _, _, _ ->
            attempts++
            delay(1_000)
            throw ConnectException()
        }

        assertFailsWith<TimeoutCancellationException> {
            withTimeout(500) { transport.post(request(), emptyMap(), byteArrayOf()) }
        }
        assertEquals(1, attempts)
    }

    @Test
    fun httpResponseDoesNotReplayAndFallbackAlsoChecksProxyPolicy() = runTest {
        var statusAttempts = 0
        val responding = CioPinnedWebPushTransport(hasProxy = { false }, probe = {}) { _, _, _ ->
            statusAttempts++
            503
        }
        assertEquals(503, responding.post(request(), emptyMap(), byteArrayOf()))
        assertEquals(1, statusAttempts)

        var blockedAttempts = 0
        val proxied = CioPinnedWebPushTransport(
            hasProxy = { it.startsWith("https://8.8.4.4:") },
            probe = {},
        ) { _, _, _ ->
            blockedAttempts++
            throw ConnectException()
        }
        assertFailsWith<UnsupportedWebPushProxy> { proxied.post(request(), emptyMap(), byteArrayOf()) }
        assertEquals(1, blockedAttempts)
    }

    private fun request(): PinnedWebPushRequest {
        val validator = WebPushEndpointValidator(resolve = {
            listOf(InetAddress.getByName("2606:4700::1111"), InetAddress.getByName("8.8.4.4"))
        })
        val resolved = assertNotNull(validator.resolveEndpoint("https://push.example.test:8443/a%2Fb?token=x%2Fy"))
        return PinnedWebPushRequest(resolved)
    }
}
