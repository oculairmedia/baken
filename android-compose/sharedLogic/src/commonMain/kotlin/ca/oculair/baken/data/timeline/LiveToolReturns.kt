package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.model.ApprovalResponseMessage
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.model.ToolReturnMessage
import kotlinx.collections.immutable.persistentListOf

/** An approval answer resolves the one request it names; a repeat of a decided one changes nothing. */
internal fun TimelineReducerInput.reduceApprovalResponse(response: ApprovalResponseMessage): TimelineReducerOutput {
    if (response.approvalRequestId == null) return unchanged()
    val request = prev.matchingApprovalEvent(response)?.takeUnless { it.approvalDecided } ?: return unchanged()
    return ingested(prev.replaceByServerId(request.decidedBy(response)), MessageId(request.serverId))
}

internal fun TimelineEvent.Confirmed.decidedBy(response: ApprovalResponseMessage): TimelineEvent.Confirmed =
    copy(approvalDecided = true, approvalDecision = response.approvalOutcome() ?: approvalDecision)

/**
 * A tool return joins the row that lists its call: the row named `tc-<tool_call_id>`, or the row of a
 * multi-call message named after its first call. One that arrives before any row lists its call is
 * parked by call id and attached when a row appends or is updated to list it.
 */
internal fun TimelineReducerInput.reduceToolReturn(returned: ToolReturnMessage): TimelineReducerOutput {
    val callId = returned.toolCallId?.takeIf { it.isNotBlank() } ?: return unchanged()
    val call = prev.rowListing(callId) ?: return parked(callId, returned)
    val answered = call.answeredBy(callId, returned)
    return ingested(
        prev.replaceByLogicalId(answered),
        MessageId(call.serverId),
        notification = returned.notificationFor(call, answered.toolReturnContentByCallId[callId]),
    )
}

/**
 * The row that lists [call]. The row named after it (`tc-<id>`) is tried first (one hash lookup); a
 * later call of the same message, or a row named otherwise (an approval request), is found by walking
 * back from the tail without allocating, and a live call sits a few rows from the end. A return whose
 * call no row lists walks every resident row before it parks: at most
 * [DEFAULT_MAX_RESIDENT_EVENTS] + [DEFAULT_EVICT_BUFFER] (2,200) rows, more only while the turn in
 * flight holds the window open (only [Timeline.append] slides it). That is once per such return, not
 * per frame.
 */
private fun Timeline.rowListing(call: String): TimelineEvent.Confirmed? {
    findByLogicalId("tc-$call")?.let { return it }
    for (i in events.indices.reversed()) {
        val row = events[i] as? TimelineEvent.Confirmed ?: continue
        if (row.toolCalls.any { it.effectiveId == call }) return row
    }
    return null
}

internal fun TimelineReducerInput.parked(callId: String, returned: ToolReturnMessage): TimelineReducerOutput =
    TimelineReducerOutput(
        next = prev,
        updatedPendingToolReturnsByCallId = pendingToolReturnsByCallId.put(callId, returned),
        emittedEvents = persistentListOf(),
        notification = null,
    )

internal fun TimelineEvent.Confirmed.answeredBy(
    callId: String,
    returned: ToolReturnMessage,
    images: List<MessageContentPart.Image> = (attachments + returned.attachments).distinct(),
): TimelineEvent.Confirmed {
    val isError = returned.isErr == true || returned.status == "error"
    val fold = foldToolReturnBodies(toolReturnContentByCallId, toolReturnTruncationByCallId, listOf(callId to returned))
    // A return with no body still completes the call.
    val bodies = if (callId in fold.contentByCallId) fold.contentByCallId else fold.contentByCallId + (callId to "")
    return copy(
        approvalDecided = approvalDecided || willCompleteWith(callId),
        toolReturnContentByCallId = bodies.toTimelinePersistentMap(),
        toolReturnIsErrorByCallId = (toolReturnIsErrorByCallId + (callId to isError)).toTimelinePersistentMap(),
        toolReturnTruncationByCallId = fold.truncationByCallId.toTimelinePersistentMap(),
        attachments = images.toTimelinePersistentList(),
    ).withRowReturnOfFirstCall(listOf(callId))
}

/** The preview is the returning call's own body, not the row's single return (which is its first call's). */
internal fun ToolReturnMessage.notificationFor(
    call: TimelineEvent.Confirmed,
    body: String?,
): PendingIngestNotification? =
    body?.takeIf { messageType == "tool_return_message" && it.isNotBlank() }
        ?.let { PendingIngestNotification(call.serverId, messageType, it.take(NOTIFICATION_PREVIEW)) }

private const val NOTIFICATION_PREVIEW = 140
