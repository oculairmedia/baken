package com.letta.mobile.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class StableSelectorWiringSourceTest {
    @Test
    fun stableSelectorsAreWiredExactlyOnceAtOwningBoundaries() {
        assertWiredOnce(
            "ui/screens/conversations/ConversationsScreen.kt",
            ".testTag(AppTestTags.SCREEN_CONVERSATIONS)",
        )
        assertWiredOnce(
            "ui/screens/conversations/ConversationsTopBar.kt",
            ".testTag(AppTestTags.CONVERSATIONS_SEARCH)",
        )
        assertWiredOnce(
            "ui/screens/conversations/ConversationsFirstRun.kt",
            ".testTag(AppTestTags.CONVERSATIONS_FIRST_RUN_WELCOME)",
        )
        assertWiredOnce(
            "ui/screens/conversations/ConversationCard.kt",
            ".testTag(AppTestTags.conversationRow(params.display.conversation.id))",
        )
        assertWiredOnce(
            "ui/screens/config/ConfigScreen.kt",
            ".testTag(AppTestTags.SCREEN_SETTINGS)",
        )
        assertWiredOnce(
            "ui/screens/config/ConfigScreen.kt",
            ".testTag(AppTestTags.SETTINGS_SERVER_CONFIGURATION)",
        )
        assertWiredOnce(
            "ui/screens/config/ConfigScreen.kt",
            ".testTag(AppTestTags.SETTINGS_API_TOKEN)",
        )
        assertWiredOnce(
            "ui/screens/agentlist/AgentListScreen.kt",
            ".testTag(AppTestTags.SCREEN_AGENTS)",
        )
        assertWiredOnce(
            "ui/screens/agentlist/AgentListScreen.kt",
            ".testTag(AppTestTags.AGENTS_CREATE)",
        )
        assertWiredOnce(
            "ui/screens/dashboard/HomeScreen.kt",
            ".testTag(AppTestTags.SCREEN_ADMIN)",
        )
        assertWiredOnce(
            "ui/screens/dashboard/HomeScreenTopBar.kt",
            ".testTag(AppTestTags.ADMIN_MENU)",
        )
        assertWiredOnce(
            "ui/screens/dashboard/HomeScreenDrawer.kt",
            ".testTag(AppTestTags.ADMIN_AGENTS)",
        )
    }

    private fun assertWiredOnce(relativePath: String, needle: String) {
        val source = java.io.File("src/main/java/com/letta/mobile/$relativePath").readText()
        var count = 0
        var cursor = 0
        while (true) {
            val match = source.indexOf(needle, cursor)
            if (match < 0) break
            count += 1
            cursor = match + needle.length
        }
        assertEquals("$needle in $relativePath", 1, count)
    }
}
