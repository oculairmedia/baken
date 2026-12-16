package com.letta.mobile.data.chat.projection

import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.model.UiToolCall
import com.letta.mobile.data.timeline.TimelineRunBoundary
import com.letta.mobile.data.timeline.TimelineRunEnvelope
import com.letta.mobile.ui.common.GroupPosition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ToolActivityAggregationTest {
    private val scope = ToolActivityScope("conversation")
    private fun tool(id: String, call: String = id, run: String? = "run", result: String? = null) = UiMessage(
        id, "assistant", "", "2026-01-01T00:00:00Z", runId = run,
        toolCalls = listOf(UiToolCall("shell", "{}", result, toolCallId = call)),
    )
    private fun render(messages: List<UiMessage>) = buildChatRenderModel(
        messages, ChatDisplayMode.Interactive, projectionScope = scope,
    ).renderItems
    private fun aggregate(messages: List<UiMessage>) = render(messages).filterIsInstance<ChatRenderItem.RunBlock>().single()

    @Test fun hydrationAndRealtimeProduceTheSameToolActivityAggregate() {
        val messages = listOf(tool("a"), tool("b"))
        val cache = IncrementalChatRenderItemsCache()
        cache.renderItems(messages.take(1), ChatDisplayMode.Interactive, ChatMessageListChange.Full, projectionScope = scope)
        val live = cache.renderItems(messages, ChatDisplayMode.Interactive, ChatMessageListChange.AppendTail, projectionScope = scope)
        assertEquals(render(messages), live)
        assertEquals(1, live.size)
        assertEquals(2, (live.single() as ChatRenderItem.RunBlock).toolActivity!!.group.toolCount)
    }

    @Test fun duplicateReplayDoesNotIncreaseCommandCount() {
        val row = aggregate(listOf(tool("a", "call"), tool("b", "call", result = "ok"), tool("c", "call")))
        assertEquals(1, row.toolActivity!!.group.toolCount)
        assertEquals("ok", row.toolActivity.group.calls.single().result)
    }

    @Test fun oneTerminalDoesNotClearConcurrentCommands() {
        assertTrue(aggregate(listOf(tool("a", result = "ok"), tool("b"))).toolActivity!!.group.isActive)
    }

    @Test fun newRunDoesNotReusePriorAggregateIdentity() {
        assertNotEquals(aggregate(listOf(tool("a"))).key, aggregate(listOf(tool("a", run = "next"))).key)
    }

    @Test fun ordinaryAssistantContentIsNotAbsorbed() {
        val prose = UiMessage("prose", "assistant", "Explanation", "", runId = "run")
        val rows = render(listOf(tool("a"), prose, tool("b")))
        assertEquals(prose, rows.filterIsInstance<ChatRenderItem.Single>().single().message)
        assertEquals(1, rows.filterIsInstance<ChatRenderItem.RunBlock>().size)
    }

    @Test fun activeTailSplitNeverBisectsAToolRun() {
        val messages = listOf(tool("a"), UiMessage("user", "user", "next", ""), tool("b"))
        val cache = IncrementalChatRenderItemsCache()
        cache.renderItems(messages.dropLast(1), ChatDisplayMode.Interactive, ChatMessageListChange.Full, projectionScope = scope)
        val rows = cache.renderItems(messages, ChatDisplayMode.Interactive, ChatMessageListChange.AppendTail, projectionScope = scope)
        assertEquals(1, rows.filterIsInstance<ChatRenderItem.RunBlock>().size)
        assertEquals(2, rows.filterIsInstance<ChatRenderItem.RunBlock>().single().toolActivity!!.group.toolCount)
    }

    @Test fun runTerminalWinsOverStaleOpenToolEvidence() {
        val rows = aggregateToolActivity(listOf(tool("a") to GroupPosition.None), scope, terminalRunIds = setOf("run"))
        val activity = (rows.values.single() as ChatRenderItem.RunBlock).toolActivity!!
        assertTrue(activity.runTerminal)
        assertFalse(activity.group.isActive)
    }

    @Test fun unknownBoundaryDoesNotMergeOrClaimTerminal() {
        val envelope = TimelineRunEnvelope(TimelineRunBoundary.Unknown, TimelineRunBoundary.Unknown)
        val rows = aggregateToolActivity(listOf(tool("a") to GroupPosition.None), scope, envelope)
        val activity = (rows.values.single() as ChatRenderItem.RunBlock).toolActivity!!
        assertTrue(activity.partial)
        assertFalse(activity.runTerminal)
        assertTrue(activity.group.isActive)
        assertEquals(1, activity.group.toolCount)
    }

    @Test fun settledPageAndLiveTailShareAggregateIdentity() {
        val message = tool("a")
        val ends = TimelineRunEnvelope(TimelineRunBoundary.Ends, TimelineRunBoundary.Ends)
        val continues = TimelineRunEnvelope(TimelineRunBoundary.Continues("run"), TimelineRunBoundary.Unknown)
        val settled = aggregateToolActivity(listOf(message to GroupPosition.None), scope, ends).values.single()
        val live = aggregateToolActivity(listOf(message to GroupPosition.None), scope, continues).values.single()
        assertEquals(settled.key, live.key)
        assertEquals(aggregate(listOf(message)).key, settled.key)
    }

    @Test fun legacySegmentsNeverCrossUserOrPersistentBoundaries() {
        val user = UiMessage("user", "user", "next", "")
        val rows = render(listOf(tool("a", run = null), user, tool("b", run = null)))
        assertEquals(2, rows.filterIsInstance<ChatRenderItem.RunBlock>().size)
        assertEquals(3, rows.map { it.key }.distinct().size)
    }

    @Test fun noSinglePlusAggregateDuplicateForOneToolMessage() {
        val rows = render(listOf(tool("a"), tool("b")))
        assertEquals(1, rows.size)
        assertTrue(rows.none { it is ChatRenderItem.Single })
        assertTrue(rows.single().containsMessageId("a"))
        assertTrue(rows.single().containsMessageId("b"))
    }
}
