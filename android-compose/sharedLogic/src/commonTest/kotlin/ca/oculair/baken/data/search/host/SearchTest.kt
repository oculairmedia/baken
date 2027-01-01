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
        val search = selectSearch(source { error("offline") }, source { recent })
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
}
