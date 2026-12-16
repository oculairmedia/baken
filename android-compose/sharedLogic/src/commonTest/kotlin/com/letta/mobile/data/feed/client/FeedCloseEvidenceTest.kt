package com.letta.mobile.data.feed.client

import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.feed.wire.FeedDelta
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.api.HostTurnState
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Presence and pending approvals must agree on the evidence in a feed close. */
class FeedCloseEvidenceTest {
    @Test
    fun aMissingOrMalformedFlagOnlyDetachesTheTurnAndLeavesItsApprovalAvailable() {
        checkClose(null, HostTurnState.Unobserved)
        checkClose(buildJsonObject { put("host_restarted", true) }, HostTurnState.Unobserved)
        val malformed = listOf(JsonNull, JsonPrimitive("true"), JsonPrimitive(1), JsonArray(emptyList()), JsonObject(emptyMap()))
        for (value in malformed) {
            checkClose(buildJsonObject { put("terminal_observed", value) }, HostTurnState.Unobserved)
        }
    }

    @Test
    fun onlyLiteralTrueConfirmsTheTurnAndSettlesItsPendingApproval() {
        checkClose(buildJsonObject { put("terminal_observed", false) }, HostTurnState.Unobserved)
        checkClose(buildJsonObject { put("terminal_observed", true) }, HostTurnState.Finished)
    }

    private fun checkClose(payload: JsonObject?, expected: HostTurnState) {
        val turns = FeedOpenTurns(AppServerRuntimeScope("agent", "conversation"))
        val rows = FeedRowProjector(AgentId("agent"), ConversationId("conversation"))
        val approval = FeedDelta(1, 1, ConversationFeedWire.KIND_STREAM_DELTA, "turn", buildJsonObject {
            put("message_type", "approval_request_message")
            put("id", "approval-call")
            put("logical_message_id", "tc-call")
            put("run_id", "run")
            put("turn_id", "turn")
            put("tool_call", buildJsonObject {
                put("tool_call_id", "call")
                put("name", "Read")
                put("arguments", "{}")
            })
        })
        turns.apply(approval)
        rows.apply(approval)
        assertEquals(FeedTurnReport("turn", "run", HostTurnState.Open), turns.report(complete = true).single())

        val close = FeedDelta(1, 2, ConversationFeedWire.KIND_TURN_CLOSED, "turn", payload)
        turns.apply(close)
        rows.apply(close)
        assertEquals(FeedTurnReport("turn", "run", expected), turns.report(complete = true).single(), payload.toString())
        val messages = rows.items().flatMap { it.messagesInOrder() }
        val call = messages.flatMap { it.toolCalls.orEmpty() }.single { it.toolCallId == "call" }
        if (expected == HostTurnState.Unobserved) {
            assertNull(call.result, payload.toString())
            assertTrue(messages.any { it.approvalRequest?.toolCalls?.any { tool -> tool.toolCallId == "call" } == true })
        } else {
            assertEquals("error", call.status)
        }
    }
}
