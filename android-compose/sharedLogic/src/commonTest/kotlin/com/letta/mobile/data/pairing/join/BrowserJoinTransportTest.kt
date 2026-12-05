package com.letta.mobile.data.pairing.join

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BrowserJoinTransportTest {
    private class FakeTransport : BrowserJoinTransport<Int, Int> {
        var failure: Throwable? = null
        var polls = mutableListOf<String?>()
        var isConnected = false
        var listenerClosed = false
        var channelClosed = false
        var sent: String? = null
        override suspend fun listen(): Int { failure?.let { throw it }; return 1 }
        override fun nodeId(listener: Int): String = JoinFixtures.browser.hex
        override suspend fun accept(listener: Int): Int = 2
        override fun remote(channel: Int): String = JoinFixtures.host.hex
        override suspend fun send(channel: Int, frame: String) { sent = frame }
        override fun poll(channel: Int): String? = polls.removeAt(0)
        override fun connected(channel: Int): Boolean = isConnected
        override fun closeChannel(channel: Int) { channelClosed = true }
        override suspend fun closeListener(listener: Int) { listenerClosed = true }
        override fun errorMessage(error: Throwable, fallback: String): String = error.message ?: fallback
    }

    @Test
    fun listenerAndChannelDelegateToTheTransport() = runTest {
        val transport = FakeTransport()
        val listener = bindBrowserJoin(transport)
        assertEquals(JoinFixtures.browser, listener.self)
        val channel = listener.accept()
        assertEquals(JoinFixtures.host, channel.remote)
        channel.send("hello")
        assertEquals("hello", transport.sent)
        transport.polls.addAll(listOf(null, "last frame", null, null))
        assertEquals("last frame", channel.receive())
        assertNull(channel.receive())
        channel.close()
        listener.close()
        assertTrue(transport.channelClosed)
        assertTrue(transport.listenerClosed)
    }

    @Test
    fun listenerErrorsPreserveCancellationAndClassifyIdentityFailure() = runTest {
        val transport = FakeTransport()
        val cancellation = CancellationException("cancelled")
        transport.failure = cancellation
        assertSame(cancellation, assertFailsWith<CancellationException> { bindBrowserJoin(transport) })
        transport.failure = IllegalStateException("no-identity")
        assertFailsWith<BrowserIdentityUnavailable> { bindBrowserJoin(transport) }
        val failure = IllegalStateException("offline")
        transport.failure = failure
        val wrapped = assertFailsWith<IllegalStateException> { bindBrowserJoin(transport) }
        assertEquals("Could not listen for sign-in: offline", wrapped.message)
        assertSame(failure, wrapped.cause)
    }

    @Test
    fun browserNamesPreferSpecificTokens() {
        assertEquals("Edge on Windows", browserDisplayName("Windows Chrome/1 Edg/1"))
        assertEquals("Chrome on Android", browserDisplayName("Linux Android Chrome/1"))
        assertEquals("Browser", browserDisplayName("curl/8"))
    }
}
