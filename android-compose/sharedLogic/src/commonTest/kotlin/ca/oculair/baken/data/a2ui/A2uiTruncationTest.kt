package ca.oculair.baken.data.a2ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json

class A2uiTruncationTest {
    @Test
    fun repairPreservesEscapedQuotesAndClosedStringsEndingInBackslashes() {
        val complete = """{"version":"a\"b"}"""
        val slash = """{"version":"a\\"}"""
        for ((original, truncated) in listOf(complete to complete.dropLast(2), slash to slash.dropLast(1))) {
            val repaired = decodeA2uiMessagesLenient(Json, truncated)
            assertEquals(decodeA2uiMessagesLenient(Json, original), repaired)
            assertEquals(1, repaired?.size)
        }
    }

    @Test
    fun arrayRepairRetriesBoundedInputAndRejectsUnrecoverableJson() {
        assertEquals(1, decodeA2uiMessagesLenient(Json, "prefix [{} trailing")?.size)
        assertEquals(0, decodeA2uiMessagesLenient(Json, "[")?.size)
        assertNull(decodeA2uiMessagesLenient(Json, "{]"))
    }
}
