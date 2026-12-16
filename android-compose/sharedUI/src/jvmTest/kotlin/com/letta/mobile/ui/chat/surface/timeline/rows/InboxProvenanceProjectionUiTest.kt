@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline.rows

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.messaging.AgentMessageDeliveryState
import com.letta.mobile.data.messaging.AgentMessageDirection
import com.letta.mobile.data.messaging.AgentMessageProvenance
import com.letta.mobile.data.model.AssistantMessage
import com.letta.mobile.data.model.LettaMessage
import com.letta.mobile.data.model.UserMessage
import com.letta.mobile.data.timeline.Timeline
import com.letta.mobile.data.timeline.TimelineReducerInput
import com.letta.mobile.data.timeline.reduceStreamFrame
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertNotNull

class InboxProvenanceProjectionUiTest {
    private fun project(frame: LettaMessage) = assertNotNull(timelineEventToUiMessage(
        reduceStreamFrame(TimelineReducerInput(Timeline("home"), frame, persistentMapOf(), agentId = "owner")).next.events.single(),
        ownAgentId = "owner",
    ))

    @Test
    fun typedForwardedProvenanceShowsInboxLabel() = runComposeUiTest {
        val message = project(AssistantMessage("forward", JsonPrimitive("Needs your decision"), date = "2026-11-02T12:00:00Z"))
            .copy(agentMessageProvenance = AgentMessageProvenance(
                AgentMessageDirection.INBOUND, "sender", "owner", msgId = "forward",
                deliveryState = AgentMessageDeliveryState.RECEIVER_CONFIRMED, forwardedFromInbox = true,
            ))
        setContent { MaterialTheme { RenderRow(single(message), callbacks = rowCallbacks(resolveAgentName = { "Sender" })) } }
        onNodeWithText("from Sender via inbox").assertExists()
        awaitText("Needs your decision")
        onNodeWithText("Needs your decision").assertExists()
    }

    @Test
    fun ordinaryHomeMessageHasNoInboxProvenance() = runComposeUiTest {
        val message = project(AssistantMessage("ordinary", JsonPrimitive("An ordinary home reply"), date = "2026-11-02T12:00:00Z"))
        setContent { MaterialTheme { RenderRow(single(message)) } }
        awaitText("An ordinary home reply")
        onNodeWithText("from", substring = true).assertDoesNotExist()
        onNodeWithText("via inbox", substring = true).assertDoesNotExist()
    }

    @Test
    fun inboundClientIdRendersTheSenderAsInterAgentInsteadOfYou() = runComposeUiTest {
        val message = project(UserMessage(
            "incoming", JsonPrimitive("Work finished"), date = "2026-11-02T12:00:00Z", otid = "a2a:v1:inbound:sender:owner",
        ))
        setContent { MaterialTheme {
            RenderRow(single(message), callbacks = rowCallbacks(resolveAgentName = { if (it == "sender") "Sender" else "Owner" }))
        } }
        awaitText("Work finished")
        onNodeWithText("Sender").assertExists()
        onNodeWithText("Inter-agent").assertExists()
        onNodeWithText("Work finished").assertExists()
        onNodeWithText("You").assertDoesNotExist()
        onNodeWithText("via inbox", substring = true).assertDoesNotExist()
    }
}
