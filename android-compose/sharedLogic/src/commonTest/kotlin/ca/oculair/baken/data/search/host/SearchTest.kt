package ca.oculair.baken.data.search.host

import ca.oculair.baken.data.search.MessageSearchCapabilities
import ca.oculair.baken.data.search.MessageSearchHit
import ca.oculair.baken.data.search.MessageSearchQuery
import ca.oculair.baken.data.search.MessageSearchSource
import ca.oculair.baken.data.search.RecentResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class SearchTest {
    private fun source(read: () -> RecentResult) = object : MessageSearchSource {
        override val capabilities = MessageSearchCapabilities.LOCAL
        override suspend fun search(query: MessageSearchQuery) = read()
    }

    @Test
    fun phoneAndWebFallback() = runTest {
        val recent = RecentResult(listOf(MessageSearchHit("c", "a", "m", "sample")))
        val search = source { error("offline") }.withFallback(source { recent })
        assertEquals(recent, search.search(MessageSearchQuery("sample")))
    }

    @Test
    fun pageTwoOnRequest() = runTest {
        val offsets = mutableListOf<Int>()
        val first = messagePage(0) { offset ->
            offsets.add(offset)
            RecentResult(List(20) { MessageSearchHit("c", null, "${offset + it}", "sample") })
        }
        assertEquals(listOf(0), offsets)
        assertEquals("20", first.more().hits.first().messageId)
        assertEquals(listOf(0, 20), offsets)
    }

    @Test
    fun capabilityArrivesAndLeaves() = runTest {
        val transport = object : ca.oculair.baken.data.transport.api.NoOpChannelTransport() {
            override var hostCapabilities = emptySet<String>()
            var calls = 0
            override suspend fun adminRpc(method: String, path: String, body: String?): Nothing {
                calls++
                error("offline")
            }
        }
        val recent = RecentResult(attemptedReads = 1)
        val search = transport.hostSearch(source { recent })
        val query = MessageSearchQuery("sample")
        assertEquals(recent, search.search(query))
        assertEquals(0, transport.calls)
        transport.hostCapabilities = setOf("chat.search")
        assertEquals(recent, search.search(query))
        assertEquals(1, transport.calls)
        transport.hostCapabilities = emptySet()
        assertEquals(recent, search.search(query))
        assertEquals(1, transport.calls)
    }
}
