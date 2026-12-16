package com.letta.mobile.data.timeline

import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.chat.projection.ToolActivityAggregate
import com.letta.mobile.data.chat.projection.ToolTimelineState
import com.letta.mobile.data.chat.projection.classifyToolCallState
import com.letta.mobile.data.chat.projection.projectToolTimelineGroupFromCalls
import com.letta.mobile.data.model.UiToolCall

/** Contains identities only, never render models or message payloads. */
data class ResidentSegmentLineage(
    val logicalKey: String,
    val displayKey: String,
    val members: Set<String>,
)

data class ResidentTimelineRow(
    val item: ChatRenderItem,
    val constituents: List<CanonicalTimelinePresentation.Row>,
    val pagingIndices: List<Int>,
) {
    fun contains(identity: String): Boolean = item.containsMessageId(identity) ||
        (item as? ChatRenderItem.RunBlock)?.toolActivity?.sourceMessageIds?.contains(identity) == true || constituents.any { row ->
        row.identity.value == identity || row.serverId == identity || row.otid == identity ||
            (row.item as? ChatRenderItem.RunBlock)?.toolActivity?.residentMembers.orEmpty().any {
                it.identity.value == identity || it.serverId == identity || it.otid == identity
            }
    }
}

data class ResidentTimelineComposition(
    val rows: List<ResidentTimelineRow>,
    val lineage: List<ResidentSegmentLineage>,
) {
    val constituents: List<CanonicalTimelinePresentation.Row> get() = rows.flatMap { it.constituents }.groupBy { it.identity }.values.map { versions -> versions.maxBy { it.revision } }
    fun indexOf(identity: String): Int? = rows.indexOfFirst { it.contains(identity) }.takeIf { it >= 0 }
}

/** Newest first. Callers discard previous lineage at every presentation/Paging generation change. */
fun composeResidentTimeline(
    settled: List<CanonicalTimelinePresentation.Row>,
    live: List<ChatRenderItem>,
    previous: List<ResidentSegmentLineage> = emptyList(),
): ResidentTimelineComposition {
    val residentIds = buildSet {
        settled.forEach { row ->
            add(row.identity.value)
            if (row.serverId.isNotBlank()) add(row.serverId)
            if (row.otid.isNotBlank()) add(row.otid)
            (row.item as? ChatRenderItem.RunBlock)?.toolActivity?.let { activity ->
                addAll(activity.sourceMessageIds)
                activity.residentMembers.forEach {
                    add(it.identity.value)
                    if (it.serverId.isNotBlank()) add(it.serverId)
                    if (it.otid.isNotBlank()) add(it.otid)
                }
            }
        }
    }
    val output = mutableListOf<ResidentTimelineRow>()
    live.forEach { item ->
        val activity = (item as? ChatRenderItem.RunBlock)?.toolActivity
        // An aggregate render key is never settlement evidence.
        val echoed = if (activity != null) activity.sourceMessageIds.all { it in residentIds }
            else when (item) {
                is ChatRenderItem.Single -> item.message.id in residentIds ||
                    item.message.clientMessageId?.let { it in residentIds } == true
                else -> false
            }
        if (!echoed) {
            val block = item as? ChatRenderItem.RunBlock
            val filtered = if (block != null && activity != null && activity.callSourceIds.isNotEmpty() && activity.sourceMessageIds.any { it in residentIds }) {
                val keep = activity.callSourceIds.filterValues { sources -> sources.any { it !in residentIds } }.keys
                val messages = block.messages.map { (message, position) ->
                    message.copy(toolCalls = message.toolCalls.orEmpty().filterIndexed { index, call ->
                        (call.toolCallId?.takeIf { it.isNotBlank() } ?: "${message.id}:$index") in keep
                    }) to position
                }
                val group = projectToolTimelineGroupFromCalls(messages.flatMap { it.first.toolCalls.orEmpty() }, activity.group.key, runId = activity.group.runId, approvalRequest = block.messages.firstNotNullOfOrNull { it.first.approvalRequest })
                if (group == null) null else block.copy(messages = messages, toolActivity = activity.copy(
                    group = group, sourceMessageIds = activity.sourceMessageIds - residentIds,
                    callSourceIds = activity.callSourceIds.filterKeys { it in keep },
                ))
            } else item
            if (filtered != null) output += ResidentTimelineRow(filtered, emptyList(), emptyList())
        }
    }
    settled.forEachIndexed { index, row ->
        val next = ResidentTimelineRow(row.item, listOf(row), listOf(index))
        val prior = output.lastOrNull()
        val a = (prior?.item as? ChatRenderItem.RunBlock)?.toolActivity
        val b = (row.item as? ChatRenderItem.RunBlock)?.toolActivity
        val run = a?.group?.runId
        val joins = a != null && b != null && a.group.key == b.group.key && run != null &&
            a.envelope.older == TimelineRunBoundary.Continues(run) &&
            b.envelope.newer == TimelineRunBoundary.Continues(run)
        if (joins) {
            output[output.lastIndex] = mergeResidentRows(requireNotNull(prior), next)
        } else output += next
    }
    val lineage = mutableListOf<ResidentSegmentLineage>()
    val used = mutableSetOf<String>()
    val keyed = output.map { row ->
        val block = row.item as? ChatRenderItem.RunBlock ?: return@map row
        val activity = block.toolActivity ?: return@map row
        val members = activity.sourceMessageIds
        val logical = activity.group.key
        val carried = previous.firstOrNull { it.logicalKey == logical && it.displayKey !in used && it.members.any(members::contains) }
        val anchor = members.minOrNull().orEmpty()
        val base = carried?.displayKey ?: "$logical:segment:${anchor.length}:$anchor"
        var display = base
        var suffix = 0
        while (!used.add(display)) display = "$base:split:${++suffix}"
        lineage += ResidentSegmentLineage(logical, display, members)
        row.copy(item = block.copy(keyOverride = display))
    }
    return ResidentTimelineComposition(keyed, lineage)
}

private fun mergeResidentRows(newer: ResidentTimelineRow, older: ResidentTimelineRow): ResidentTimelineRow {
    val newBlock = newer.item as ChatRenderItem.RunBlock
    val oldBlock = older.item as ChatRenderItem.RunBlock
    val a = requireNotNull(newBlock.toolActivity)
    val b = requireNotNull(oldBlock.toolActivity)
    val calls = linkedMapOf<String, UiToolCall>()
    (oldBlock.messages + newBlock.messages).forEach { (message, _) ->
        message.toolCalls.orEmpty().forEachIndexed { index, call ->
            val id = call.toolCallId?.takeIf { it.isNotBlank() } ?: "${message.id}:$index"
            val prior = calls[id]
            calls[id] = if (prior != null && classifyToolCallState(prior) !in setOf(ToolTimelineState.Running, ToolTimelineState.AwaitingApproval) &&
                call.result == null && call.status == null) prior else call
        }
    }
    val approval = (newBlock.messages + oldBlock.messages).firstNotNullOfOrNull { it.first.approvalRequest }
    val group = requireNotNull(projectToolTimelineGroupFromCalls(calls.values.toList(), a.group.key, runId = a.group.runId, approvalRequest = approval))
    val state = when {
        group.calls.any { it.state == ToolTimelineState.AwaitingApproval } -> ToolTimelineState.AwaitingApproval
        group.calls.any { it.state == ToolTimelineState.Running } -> ToolTimelineState.Running
        else -> group.state
    }
    val activity = ToolActivityAggregate(
        group.copy(state = state), a.sourceMessageIds + b.sourceMessageIds, a.partial || b.partial,
        a.runTerminal || b.runTerminal,
        (a.residentMembers + b.residentMembers).groupBy { it.identity }.values.map { versions -> versions.maxBy { it.revision } },
        TimelineRunEnvelope(b.envelope.older, a.envelope.newer),
        (a.callSourceIds.keys + b.callSourceIds.keys).associateWith { a.callSourceIds[it].orEmpty() + b.callSourceIds[it].orEmpty() },
    )
    val first = newBlock.messages.first()
    return ResidentTimelineRow(
        newBlock.copy(messages = listOf(first.first.copy(toolCalls = calls.values.toList(), approvalRequest = approval) to first.second), toolActivity = activity),
        newer.constituents + older.constituents, newer.pagingIndices + older.pagingIndices,
    )
}
