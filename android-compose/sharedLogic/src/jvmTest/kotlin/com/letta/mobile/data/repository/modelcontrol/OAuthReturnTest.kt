package com.letta.mobile.data.repository.modelcontrol

import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OAuthReturnTest {
    @Test
    fun registeredCallbackRequiresTheExactState() = runBlocking {
        withTimeout(10_000) {
            val ready = CompletableDeferred<String>()
            val result = async(Dispatchers.IO) { awaitOAuthReturn("expected") { ready.complete(it) } }
            val url = ready.await()
            assertEquals("http://localhost:53692/callback", url)
            assertEquals(400, request("$url?code=invalid"))
            assertEquals(400, request("$url?code=invalid&state=old"))
            assertEquals(400, request("$url?code=invalid&state=expected&state=old"))
            assertEquals(200, request("$url?code=valid&state=expected"))
            assertEquals("valid", result.await())
        }
    }

    @Test
    fun ignoresInvalidRequestsAndClosesAfterOneCode() = runBlocking {
        withTimeout(10_000) {
            val ready = CompletableDeferred<String>()
            val result = async(Dispatchers.IO) { awaitOAuthReturn(null) { ready.complete(it) } }
            val url = ready.await()
            assertEquals("127.0.0.1", URI(url).host)
            assertEquals(400, request("$url-wrong?code=invalid"))
            assertEquals(400, request("$url?code=a&code=b"))
            assertEquals(200, request("$url?code=test%2Bcode"))
            assertEquals("test+code", result.await())
            assertTrue(runCatching { request("$url?code=replay") }.isFailure)
        }
    }

    @Test
    fun cancellationReleasesListener() = runBlocking {
        withTimeout(10_000) {
            val ready = CompletableDeferred<String>()
            val listener = async(Dispatchers.IO) { awaitOAuthReturn(null) { ready.complete(it) } }
            val url = ready.await()
            listener.cancelAndJoin()
            assertTrue(runCatching { request("$url?code=late") }.isFailure)
        }
    }

    private fun request(url: String): Int {
        val connection = URI(url).toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        return try {
            connection.connectTimeout = 2000
            connection.readTimeout = 2000
            val status = connection.responseCode
            if (status == 200) {
                assertEquals("no-store", connection.getHeaderField("Cache-Control"))
                assertFalse(connection.inputStream.bufferedReader().use { it.readText() }.contains("test+code"))
            }
            status
        } finally {
            connection.disconnect()
        }
    }
}
