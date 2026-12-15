package com.letta.mobile.feature.chat.screen

import androidx.paging.PagingData
import com.letta.mobile.data.chat.projection.ChatRenderItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Test

class OpeningPresentationTest {
    @Test
    fun `an unbound or unidentified presentation cannot be retained`() {
        val presentation = ChatPagingPresentation(
            settled = flowOf(PagingData.empty()),
            live = MutableStateFlow<List<ChatRenderItem>>(emptyList()),
            close = {},
        )
        assertNull(openingPresentation(null, "conversation"))
        assertNull(openingPresentation(presentation, "conversation"))
        presentation.conversationId = "conversation"
        assertNull(openingPresentation(presentation, "conversation"))
        presentation.hasBoundRoute = true
        assertSame(presentation, openingPresentation(presentation, "conversation"))
        assertNull(openingPresentation(presentation, "other"))
    }

    @Test
    fun `opening preserves a same conversation presentation until replacement is ready`() {
        val retained = ChatPagingPresentation(
            settled = flowOf(PagingData.empty()),
            live = MutableStateFlow<List<ChatRenderItem>>(emptyList()),
            close = {},
        )
        retained.hasBoundRoute = true
        retained.conversationId = "conversation"

        assertSame(retained, openingPresentation(retained, conversationId = "conversation"))
        assertNull(openingPresentation(retained, conversationId = "different"))
    }
}
