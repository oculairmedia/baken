@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.exchanges.AgentExchangePublicReply
import com.letta.mobile.data.chat.exchanges.AgentExchangeRound
import com.letta.mobile.data.chat.exchanges.AgentExchangeState
import com.letta.mobile.data.chat.exchanges.AgentExchangeTimelineProjection
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.ui.chat.exchanges.AgentExchangeRowTags
import com.letta.mobile.ui.chat.render.ChatUiState
import com.letta.mobile.ui.chat.render.ConversationState
import com.letta.mobile.ui.chat.session.ChatSurfaceCapabilities
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.surface.ChatSurfaceAppearance
import com.letta.mobile.ui.chat.surface.RecordingChatActions
import com.letta.mobile.ui.chat.surface.setPointerContent
import kotlinx.collections.immutable.toPersistentList
import kotlin.test.Test
import kotlin.test.assertEquals

/** The exchange rows consume the same selected-conversation state in the real legacy timeline. */
class AgentExchangeTimelineUiTest {
    private val sender = AgentId("agent-origin")
    private val recipient = AgentId("agent-recipient")
    private val destination = ConversationId("conv-recipient-a")

    private val replayTaskA = AgentExchangeTimelineProjection(
        exchangeId = "ax-task-a-recipient",
        originTaskId = "task-a",
        sender = sender,
        recipient = recipient,
        state = AgentExchangeState.Replied,
        authorizedConversation = destination,
        rounds = listOf(
            AgentExchangeRound(
                "ar-task-a-1",
                "Task A: inspect the database schema.",
                AgentExchangePublicReply(recipient, sender, "Schema has migration 001_init."),
            ),
            AgentExchangeRound(
                "ar-task-a-2",
                "Task A follow-up: include every migration name.",
                AgentExchangePublicReply(
                    recipient,
                    sender,
                    "Schema has migrations 001_init and 002_indexes.",
                ),
            ),
        ),
    )

    private fun androidx.compose.ui.test.ComposeUiTest.show(
        exchanges: List<AgentExchangeTimelineProjection>,
        opener: ((String, String) -> Unit)? = null,
    ) {
        setPointerContent {
            MaterialTheme {
                Box(Modifier.size(width = 420.dp, height = 640.dp)) {
                    ChatTimeline(
                        state = ChatUiState(
                            conversationState = ConversationState.Ready("conv-origin"),
                            isLoadingMessages = false,
                            agentExchanges = exchanges.toPersistentList(),
                        ),
                        pagedTimeline = null,
                        actions = RecordingChatActions(),
                        capabilities = ChatSurfaceCapabilities.Default,
                        host = ChatSurfaceHost(openExchangeConversation = opener),
                        appearance = ChatSurfaceAppearance(),
                    )
                }
            }
        }
    }

    @Test
    fun replayRendersOneStableRowWithBothRepliesAndNoDuplicate() = runComposeUiTest {
        show(listOf(replayTaskA, replayTaskA))

        onAllNodesWithTag(AgentExchangeRowTags.row(replayTaskA.exchangeId)).assertCountEquals(1)
        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithText("Schema has migration 001_init.").assertExists()
        onNodeWithText("Schema has migrations 001_init and 002_indexes.").assertExists()
    }

    @Test
    fun authorizedReplayDestinationUsesTheSharedNavigationOpener() = runComposeUiTest {
        var opened: Pair<String, String>? = null
        show(listOf(replayTaskA)) { agent, conversation -> opened = agent to conversation }

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithTag(AgentExchangeRowTags.open(replayTaskA.exchangeId)).performClick()
        runOnIdle { assertEquals(recipient.value to destination.value, opened) }
    }

    @Test
    fun unauthorizedReplayHidesNavigationEvenWhenTheHostCanOpenSubagents() = runComposeUiTest {
        show(listOf(replayTaskA.copy(exchangeId = "ax-untrusted", authorizedConversation = null)))

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithTag(AgentExchangeRowTags.open("ax-untrusted")).assertDoesNotExist()
    }
}
