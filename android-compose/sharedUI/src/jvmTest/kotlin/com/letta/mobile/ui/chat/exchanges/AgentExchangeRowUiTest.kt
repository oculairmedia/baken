@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.exchanges

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.chat.exchanges.AgentExchangePublicReply
import com.letta.mobile.data.chat.exchanges.AgentExchangeRound
import com.letta.mobile.data.chat.exchanges.AgentExchangeState
import com.letta.mobile.data.chat.exchanges.AgentExchangeTimelineProjection
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import kotlin.test.Test
import kotlin.test.assertEquals

class AgentExchangeRowUiTest {
    private val sender = AgentId("agent-origin")
    private val recipient = AgentId("agent-recipient")
    private val destination = ConversationId("conv-recipient-a")
    private val origin = AgentExchangeTimelineProjection(
        exchangeId = "ax-task-a-recipient",
        originTaskId = "task-a",
        sender = sender,
        recipient = recipient,
        state = AgentExchangeState.Queued,
        rounds = listOf(AgentExchangeRound("ar-task-a-1", "Task A: inspect the database schema.")),
        authorizedConversation = destination,
    )

    @Test
    fun originRowShowsExactExchangeAndExpandsItsRoundInPlace() = runComposeUiTest {
        setContent { MaterialTheme { AgentExchangeRow(exchange = origin) } }

        onNodeWithTag(AgentExchangeRowTags.row(origin.exchangeId)).assertIsDisplayed()
        onNodeWithText(sender.value).assertIsDisplayed()
        onNodeWithText(recipient.value).assertIsDisplayed()
        onNodeWithText("Queued").assertIsDisplayed()
        onNodeWithText("Task A: inspect the database schema.").assertDoesNotExist()

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()

        onNodeWithTag(AgentExchangeRowTags.round(origin.exchangeId, "ar-task-a-1")).assertIsDisplayed()
        onNodeWithText("Task A: inspect the database schema.").assertIsDisplayed()
    }

    @Test
    fun followupsPreserveOrderedPublicRoundsAndReplies() = runComposeUiTest {
        val complete = origin.copy(
            state = AgentExchangeState.Replied,
            rounds = listOf(
                AgentExchangeRound(
                    "ar-task-a-1",
                    "Task A: inspect the database schema.",
                    AgentExchangePublicReply(recipient, sender, "Schema has migrations 001_init."),
                ),
                AgentExchangeRound(
                    "ar-task-a-2",
                    "Task A follow-up: include migration names.",
                    AgentExchangePublicReply(
                        recipient,
                        sender,
                        "Migration 002_indexes adds the indexes.",
                    ),
                ),
            ),
        )
        setContent { MaterialTheme { AgentExchangeRow(exchange = complete) } }

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithTag(AgentExchangeRowTags.round(complete.exchangeId, "ar-task-a-1")).assertIsDisplayed()
        onNodeWithTag(AgentExchangeRowTags.reply(complete.exchangeId, "ar-task-a-1")).assertIsDisplayed()
        onNodeWithTag(AgentExchangeRowTags.round(complete.exchangeId, "ar-task-a-2")).assertIsDisplayed()
        onNodeWithTag(AgentExchangeRowTags.reply(complete.exchangeId, "ar-task-a-2")).assertIsDisplayed()
        onNodeWithText("Task A follow-up: include migration names.").assertIsDisplayed()
        onNodeWithText("Migration 002_indexes adds the indexes.").assertIsDisplayed()
    }

    @Test
    fun navigationIsOnlyRenderedForAnAuthorizedTargetAndUsesTypedTarget() = runComposeUiTest {
        var opened: Pair<String, String>? = null
        setContent {
            MaterialTheme {
                AgentExchangeRow(origin, onOpenConversation = { agent, conversation ->
                    opened = agent to conversation
                })
            }
        }

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithTag(AgentExchangeRowTags.open(origin.exchangeId)).assertIsDisplayed().performClick()
        runOnIdle { assertEquals(recipient.value to destination.value, opened) }
    }

    @Test
    fun navigationFailsClosedWithoutAnAuthorizedTarget() = runComposeUiTest {
        var opened = false
        val unauthorized = origin.copy(exchangeId = "ax-unauthorized", authorizedConversation = null)
        setContent {
            MaterialTheme { AgentExchangeRow(unauthorized, onOpenConversation = { _, _ -> opened = true }) }
        }

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithTag(AgentExchangeRowTags.open(unauthorized.exchangeId)).assertDoesNotExist()
        runOnIdle { assertEquals(false, opened) }
    }

    @Test
    fun concurrentSameRecipientRowsKeepTheirOwnRounds() = runComposeUiTest {
        val second = origin.copy(
            exchangeId = "ax-task-b-recipient",
            originTaskId = "task-b",
            authorizedConversation = ConversationId("conv-recipient-b"),
            rounds = listOf(AgentExchangeRound("ar-task-b-1", "Task B: inspect the authentication flow.")),
        )
        setContent {
            MaterialTheme {
                Column {
                    AgentExchangeRow(exchange = origin)
                    AgentExchangeRow(exchange = second)
                }
            }
        }

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithText("Task A: inspect the database schema.").assertIsDisplayed()
        onNodeWithText("Task B: inspect the authentication flow.").assertDoesNotExist()
        onNodeWithTag(AgentExchangeRowTags.row(second.exchangeId)).assertIsDisplayed()
    }

    @Test
    fun replayUpdatePreservesExpansionAndUpdatesTheSameExchange() = runComposeUiTest {
        var exchange by mutableStateOf(origin)
        setContent { MaterialTheme { AgentExchangeRow(exchange = exchange) } }

        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        exchange = origin.copy(
            state = AgentExchangeState.Replied,
            rounds = listOf(
                AgentExchangeRound(
                    "ar-task-a-1",
                    "Task A: inspect the database schema.",
                    AgentExchangePublicReply(
                        recipient,
                        sender,
                        "Schema has migrations 001_init and 002_indexes.",
                    ),
                ),
            ),
        )

        onNodeWithTag(AgentExchangeRowTags.row(origin.exchangeId)).assertIsDisplayed()
        onNodeWithTag(AgentExchangeRowTags.round(origin.exchangeId, "ar-task-a-1")).assertIsDisplayed()
        onNodeWithText("Schema has migrations 001_init and 002_indexes.").assertIsDisplayed()
    }

    @Test
    fun observableFailureStatusRendersWithoutChangingPublicRoundText() = runComposeUiTest {
        val failed = origin.copy(exchangeId = "ax-failed", state = AgentExchangeState.Failed)
        setContent { MaterialTheme { AgentExchangeRow(exchange = failed) } }

        onNodeWithText("Failed").assertIsDisplayed()
        onAllNodesWithContentDescription("Expand agent exchange")[0].performClick()
        onNodeWithText("Task A: inspect the database schema.").assertTextContains("Task A: inspect the database schema.")
    }
}
