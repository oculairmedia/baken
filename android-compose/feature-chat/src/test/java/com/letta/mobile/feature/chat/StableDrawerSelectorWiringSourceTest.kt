package com.letta.mobile.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class StableDrawerSelectorWiringSourceTest {
    @Test
    fun scaffoldAdaptersKeepConversationAndAdminCallbacksWired() {
        val source = java.io.File(
            "src/main/java/com/letta/mobile/feature/chat/screen/AgentScaffoldBodySections.kt",
        ).readText()

        assertEquals(
            1,
            source.countExact("closeDrawerAndRun(state) { params.navigation.onNavigateToAdmin?.invoke() }"),
        )
        assertEquals(
            1,
            source.countExact("closeDrawerAndRun(state) { params.navigation.onNavigateToConversationList?.invoke() }"),
        )
    }

    private fun String.countExact(needle: String): Int {
        var count = 0
        var cursor = 0
        while (true) {
            val match = indexOf(needle, cursor)
            if (match < 0) return count
            count += 1
            cursor = match + needle.length
        }
    }
}
