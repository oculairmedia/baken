package com.letta.mobile.data.chat.projection

import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.model.UiToolCall
import com.letta.mobile.data.timeline.TimelineRunBoundary
import com.letta.mobile.data.timeline.TimelineRunEnvelope
import com.letta.mobile.ui.common.GroupPosition

/** Explicit ownership supplied by the selected conversation, never inferred from message content. */
data class ToolActivityScope(val conversationId: String) {
    init { require(conversationId.isNotBlank()) }
}

/** Metadata only: each absorbed durable record still participates in settlement acknowledgement. */
data class ToolActivityResidentMember(
    val identity: com.letta.mobile.data.timeline.TimelineMessageId,
    val revision: Long,
    val serverId: String,
    val otid: String,
)

/** A bounded projection of resident evidence; no history or output-body cache is retained. */
data class ToolActivityAggregate(
    val group: ToolTimelineGroup,
    val sourceMessageIds: Set<String>,
    val partial: Boolean,
    val runTerminal: Boolean,
    val residentMembers: List<ToolActivityResidentMember> = emptyList(),
    val envelope: TimelineRunEnvelope = TimelineRunEnvelope(TimelineRunBoundary.Unknown, TimelineRunBoundary.Unknown),
    val callSourceIds: Map<String, Set<String>> = emptyMap(),
)

/**
 * Entries are chronological. Null entries are physical gaps and must break legacy segments.
 * Exact run IDs join only within this input; an Unknown edge never imports adjacent evidence.
 */
fun aggregateToolActivity(
    entries: List<Pair<UiMessage, GroupPosition>?>,
    scope: ToolActivityScope,
    envelope: TimelineRunEnvelope = TimelineRunEnvelope(TimelineRunBoundary.Ends, TimelineRunBoundary.Unknown),
    terminalRunIds: Set<String> = emptySet(),
): Map<Int, ChatRenderItem> {
    val buckets = linkedMapOf<String, MutableList<Int>>()
    val output = linkedMapOf<Int, ChatRenderItem>()
    var legacyAnchor: String? = null
    entries.forEachIndexed { index, entry ->
        val message = entry?.first
        if (message == null || message.role == "user" || message.agentMessageProvenance != null) legacyAnchor = null
        if (entry == null) return@forEachIndexed
        val run = message!!.runId?.takeIf { it.isNotBlank() }
        if (message.role == "assistant" && legacyAnchor == null) legacyAnchor = message.id
        if (!message.isOrdinaryToolActivity()) {
            output[index] = ChatRenderItem.Single(message, entry.second)
            return@forEachIndexed
        }
        val identity = run?.let { "run:${it.length}:$it" } ?: "legacy:${legacyAnchor ?: message.id}"
        val key = "tool-activity:${scope.conversationId.length}:${scope.conversationId}:$identity"
        buckets.getOrPut(key) { mutableListOf() }.add(index)
    }
    for ((key, indices) in buckets) {
        val first = requireNotNull(entries[indices.first()]).first
        val run = first.runId?.takeIf { it.isNotBlank() }
        val terminal = run != null && run in terminalRunIds
        val partial = (indices.first() == entries.indexOfFirst { it != null } && envelope.older != TimelineRunBoundary.Ends) ||
            (indices.last() == entries.indexOfLast { it != null } && envelope.newer != TimelineRunBoundary.Ends)
        val calls = linkedMapOf<String, UiToolCall>()
        val callSources = linkedMapOf<String, MutableSet<String>>()
        for (index in indices) {
            val message = requireNotNull(entries[index]).first
            message.toolCalls.orEmpty().forEachIndexed { callIndex, call ->
                val id = call.toolCallId?.takeIf { it.isNotBlank() } ?: "${message.id}:$callIndex"
                callSources.getOrPut(id) { linkedSetOf() }.add(message.id)
                val prior = calls[id]
                // Replay cannot reopen a completed call. A result updates only its own ID.
                calls[id] = if (prior != null && classifyToolCallState(prior).let {
                    it != ToolTimelineState.Running && it != ToolTimelineState.AwaitingApproval
                } && call.result == null && call.status == null) prior else call
            }
        }
        val folded = calls.values.map { call ->
            if (terminal && classifyToolCallState(call) == ToolTimelineState.Running) call.copy(settled = true) else call
        }
        val approval = indices.firstNotNullOfOrNull { entries[it]?.first?.approvalRequest }
        val projected = requireNotNull(projectToolTimelineGroupFromCalls(folded, key, runId = run, approvalRequest = approval))
        val group = if (projected.calls.any { it.state == ToolTimelineState.Running }) {
            projected.copy(state = ToolTimelineState.Running)
        } else projected
        val sources = indices.mapTo(linkedSetOf()) { requireNotNull(entries[it]).first.id }
        val aggregate = ToolActivityAggregate(group, sources, partial && !terminal, terminal,
            envelope = TimelineRunEnvelope(
                if (indices.first() == 0) envelope.older else TimelineRunBoundary.Ends,
                if (indices.last() == entries.lastIndex) envelope.newer else TimelineRunBoundary.Ends,
            ),
            callSourceIds = callSources,
        )
        val message = first.copy(toolCalls = folded, approvalRequest = approval)
        output[indices.last()] = ChatRenderItem.RunBlock(
            runId = run ?: key,
            messages = listOf(message to GroupPosition.None),
            stableKey = key,
            toolActivity = aggregate,
        )
    }
    return output
}

private fun UiMessage.isOrdinaryToolActivity(): Boolean =
    role == "assistant" && !toolCalls.isNullOrEmpty() && content.isBlank() &&
        !isReasoning && !isError && generatedUi == null && attachments.isEmpty() &&
        approvalResponse == null && agentMessageProvenance == null &&
        subagentNotification == null
