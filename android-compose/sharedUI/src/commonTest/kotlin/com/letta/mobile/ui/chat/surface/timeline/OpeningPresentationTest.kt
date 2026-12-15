package com.letta.mobile.ui.chat.surface.timeline

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

class OpeningPresentationTest {
    @Test
    fun retainsOnlyTheBoundConversation() {
        val content = listOf("cached row")
        assertSame(content, retainOpeningPresentation(content, "a", "a"))
        assertNull(retainOpeningPresentation(content, "a", "b"))
        assertNull(retainOpeningPresentation(content, null, "a"))
        assertNull(retainOpeningPresentation<List<String>>(null, "a", "a"))
    }
}
