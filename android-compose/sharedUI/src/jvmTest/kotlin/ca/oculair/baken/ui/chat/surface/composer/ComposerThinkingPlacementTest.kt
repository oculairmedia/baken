@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.timeline.ChatTimelineSnapshot
import ca.oculair.baken.ui.chat.surface.timeline.ChatTimelineTags
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertTrue
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost

/**
 * letta-mobile-ckmub.1 (hard cut S4): on a phone the thinking token sits over the composer bar, as
 * the legacy composer drew it, not as a timeline row; a pointer host (no composer companion without
 * a mascot) keeps the timeline row.
 */
class ComposerThinkingPlacementTest {
    private val thinking = ChatUiState(
        conversationState = ConversationState.Ready("c1"),
        isLoadingMessages = false,
        isStreaming = true,
        isAgentTyping = true,
        agentId = "agent-without-mascot",
        messages = persistentListOf(UiMessage(id = "u1", role = "user", content = "update the changelog", timestamp = "2026-10-11T16:06:00Z")),
    )

    private fun ComposeUiTest.page(style: LettaInput) = setContent {
        MaterialTheme {
            Column(Modifier.size(400.dp, 600.dp)) {
                ProvideLettaHost(LettaHost(input = style)) {
                    ChatTimelineSnapshot(
                        state = thinking,
                        actions = RecordingChatActions(),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
                if (style == LettaInput.Touch) ComposerThinkingSnapshot(thinking, Modifier.fillMaxWidth())
            }
        }
    }

    @Test
    fun touchComposerCarriesTheThinkingTokenAtThePageFoot() = runComposeUiTest {
        page(LettaInput.Touch)
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        onNodeWithTag(ChatTimelineTags.THINKING).assertDoesNotExist()
        val token = onNodeWithTag(ComposerTestTags.TOUCH_COMPANION_STATUS).assertExists().getBoundsInRoot()
        // The token's own inset (xs) is all that separates it from the page's foot.
        assertTrue(token.bottom >= 590.dp, "the token sits at the foot, over the composer: ${token.bottom}")
    }

    @Test
    fun pointerTimelineKeepsItsThinkingRow() = runComposeUiTest {
        page(LettaInput.Pointer)
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        onNodeWithTag(ChatTimelineTags.THINKING).assertExists()
    }

    private companion object {
        const val SETTLE_MILLIS = 1_000L
    }
}
