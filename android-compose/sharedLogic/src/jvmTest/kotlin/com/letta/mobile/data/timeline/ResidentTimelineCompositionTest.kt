package com.letta.mobile.data.timeline

import com.letta.mobile.data.chat.projection.*
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.model.UiToolCall
import com.letta.mobile.ui.common.GroupPosition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ResidentTimelineCompositionTest {
    private fun row(id: String, boundary: TimelineRunBoundary = TimelineRunBoundary.Continues("run")): CanonicalTimelinePresentation.Row {
        val message = UiMessage(id, "assistant", "", "", runId = "run", toolCalls = listOf(UiToolCall("shell", "{}", null, toolCallId = id)))
        val item = aggregateToolActivity(listOf(message to GroupPosition.None), ToolActivityScope("conversation"), TimelineRunEnvelope(boundary, boundary)).values.single()
        return CanonicalTimelinePresentation.Row(TimelineMessageId(id), 1, item, serverId = id)
    }

    @Test fun residentPagesCombineOneRunIntoOneAggregate() {
        val result = composeResidentTimeline(listOf(row("b"), row("a")), emptyList())
        assertEquals(1, result.rows.size)
        assertEquals(2, (result.rows.single().item as ChatRenderItem.RunBlock).toolActivity!!.group.toolCount)
        assertEquals(listOf(0, 1), result.rows.single().pagingIndices)
    }

    @Test fun endedBoundariesAndSplitLineageRemainDistinct() {
        val joined = composeResidentTimeline(listOf(row("b"), row("a")), emptyList())
        val split = composeResidentTimeline(listOf(row("b", TimelineRunBoundary.Ends), row("a", TimelineRunBoundary.Ends)), emptyList(), joined.lineage)
        assertEquals(2, split.rows.size)
        assertNotEquals(split.rows[0].item.key, split.rows[1].item.key)
        assertEquals(1, split.indexOf("a"))
    }

    @Test fun unknownBoundaryKeepsPartialAggregatesSeparate() {
        val result = composeResidentTimeline(listOf(row("b", TimelineRunBoundary.Unknown), row("a", TimelineRunBoundary.Unknown)), emptyList())
        assertEquals(2, result.rows.size)
        assertNotEquals(result.rows[0].item.key, result.rows[1].item.key)
    }

    @Test fun settledFragmentDoesNotHideUnsettledLiveMembers() {
        val result = composeResidentTimeline(listOf(row("a", TimelineRunBoundary.Unknown)), listOf(row("b", TimelineRunBoundary.Unknown).item))
        assertEquals(2, result.rows.size)
        assertEquals(0, result.indexOf("b"))
    }

    @Test fun partiallyEchoedLiveAggregatePrunesOnlyResidentCalls() {
        val a = row("a", TimelineRunBoundary.Unknown).item as ChatRenderItem.RunBlock
        val b = row("b", TimelineRunBoundary.Unknown).item as ChatRenderItem.RunBlock
        val live = aggregateToolActivity(a.messages + b.messages, ToolActivityScope("conversation")).values.single()
        val result = composeResidentTimeline(listOf(row("a", TimelineRunBoundary.Unknown)), listOf(live))
        val overlay = (result.rows.first().item as ChatRenderItem.RunBlock).toolActivity!!
        assertEquals(setOf("b"), overlay.sourceMessageIds)
        assertEquals(1, overlay.group.toolCount)
        assertEquals(2, result.rows.size)
    }

    @Test fun approvalRequestRemainsReachableFromAggregate() {
        val original = row("a").item as ChatRenderItem.RunBlock
        val request = com.letta.mobile.data.model.UiApprovalRequest("approval", emptyList())
        val message = original.messages.single().first.copy(approvalRequest = request)
        val approval = aggregateToolActivity(listOf(message to GroupPosition.None), ToolActivityScope("conversation"),
            TimelineRunEnvelope(TimelineRunBoundary.Continues("run"), TimelineRunBoundary.Continues("run"))).values.single()
        val result = composeResidentTimeline(listOf(row("b"), row("a").copy(item = approval)), emptyList())
        val block = result.rows.single().item as ChatRenderItem.RunBlock
        assertEquals(request, block.messages.single().first.approvalRequest)
    }

    @Test fun absorbedConstituentsAcknowledgeSettlement() {
        val input = listOf(row("b"), row("a"))
        val result = composeResidentTimeline(input, emptyList())
        assertEquals(input, result.constituents)
        assertEquals(0, result.indexOf("a"))
    }

    @Test fun evictionKeepsOverlappingSegmentKeyAndDropsAbsentLineage() {
        val first = composeResidentTimeline(listOf(row("b"), row("a")), emptyList())
        val second = composeResidentTimeline(listOf(row("b")), emptyList(), first.lineage)
        assertEquals(first.rows.single().item.key, second.rows.single().item.key)
        assertEquals(emptyList(), composeResidentTimeline(emptyList(), emptyList(), second.lineage).lineage)
    }
}
