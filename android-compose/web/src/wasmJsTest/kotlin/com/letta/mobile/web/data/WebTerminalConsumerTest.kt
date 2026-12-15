package com.letta.mobile.web.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebTerminalConsumerTest {
    @Test
    fun blockedStorageKeepsOneConsumerAcrossSessionRebuilds() {
        var reads = 0
        var writes = 0
        var minted = 0
        val consumer by pageTerminalConsumer(
            read = {
                reads++
                error("Storage blocked")
            },
            write = { _, _ ->
                writes++
                error("Storage blocked")
            },
            newId = {
                minted++
                "page-$minted"
            },
        )

        val firstSession = consumer
        assertEquals("letta-web:page-1", firstSession.value)
        assertEquals(firstSession, consumer)
        assertEquals(1, reads)
        assertEquals(1, writes)
        assertEquals(1, minted)
    }

    @Test
    fun rejectedWriteDoesNotMintAnotherIdForTheNextSession() {
        var writes = 0
        var minted = 0
        val consumer by pageTerminalConsumer(
            read = { null },
            write = { _, _ ->
                writes++
                error("Quota exceeded")
            },
            newId = {
                minted++
                "page-$minted"
            },
        )

        val firstSession = consumer
        assertEquals(firstSession, consumer)
        assertEquals(1, writes)
        assertEquals(1, minted)
    }

    @Test
    fun invalidStoredIdIsReplacedOnceAndReloadReusesTheValidId() {
        val storage = mutableMapOf("letta.web.terminalConsumerId" to "invalid id")
        val writes = mutableListOf<String>()
        fun loadPage() = pageTerminalConsumer(
            read = storage::get,
            write = { key, value ->
                writes.add(key)
                storage[key] = value
            },
            newId = { "new-tab" },
        )

        val firstPage by loadPage()
        assertEquals("letta-web:new-tab", firstPage.value)
        assertEquals(listOf("letta.web.terminalConsumerId"), writes)
        assertEquals(firstPage.value, storage["letta.web.terminalConsumerId"])
        writes.clear()
        val reloaded by loadPage()
        assertEquals(firstPage, reloaded)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun validStoredIdIsUsedWithoutGeneratingOrWritingAnId() {
        var wrote = false
        val consumer by pageTerminalConsumer(
            read = { "letta-web:existing" },
            write = { _, _ -> wrote = true },
            newId = { error("Unexpected mint") },
        )

        assertEquals("letta-web:existing", consumer.value)
        assertFalse(wrote)
    }
}
