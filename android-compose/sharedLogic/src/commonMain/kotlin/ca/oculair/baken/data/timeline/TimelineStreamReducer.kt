package ca.oculair.baken.data.timeline

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.model.ApprovalResponseMessage
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ReasoningMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.SyntheticSkillEnvelopeDetector
import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.util.Telemetry
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.toPersistentList

data class TimelineReducerInput(
    val prev: Timeline,
    val frame: LettaMessage,
    val pendingToolReturnsByCallId: PersistentMap<String, ToolReturnMessage>,
    val source: String = "unknown",
    // letta-mobile-c4igq.4: owning agent of the frame (from the runtime scope),
    // threaded onto the produced Confirmed event for render scoping. Null-default
    // keeps existing callers/tests unaffected.
    val agentId: String? = null,
)

data class TimelineReducerOutput(
    val next: Timeline,
    val updatedPendingToolReturnsByCallId: PersistentMap<String, ToolReturnMessage>,
    val emittedEvents: PersistentList<TimelineSyncEvent>,
    val notification: PendingIngestNotification?,
)

fun reduceStreamFrame(input: TimelineReducerInput): TimelineReducerOutput {
    // Loaded skill documents are model-only context, not conversation rows.
    if (SyntheticSkillEnvelopeDetector.isSyntheticSkillEnvelope(input.frame)) return input.unchanged()
    input.recordFrameFlow()
    return when (val message = input.frame) {
        is ApprovalResponseMessage -> input.reduceApproval(message)
        is ToolReturnMessage -> input.reduceStreamToolReturn(message)
        else -> input.reduceConversationFrame()
    }
}

private fun TimelineReducerInput.recordFrameFlow() {
    // FrameFlowDiag: content-length at the reducer INGEST gate. Compare against
    // gate1.emit (IrohChannelTransport) to locate where fragment characters are
    // dropped between transport emit and reducer ingest.
    if (ca.oculair.baken.data.transport.iroh.IrohFrameFlowDiagnostics.enabled()) {
        when (val message = frame) {
            is AssistantMessage -> ca.oculair.baken.data.transport.iroh.IrohFrameFlowDiagnostics.record(
                "gate.reduceIngest.$source", message.otid ?: message.id, "assistant_message", message.content,
            )
            is ReasoningMessage -> ca.oculair.baken.data.transport.iroh.IrohFrameFlowDiagnostics.record(
                "gate.reduceIngest.$source", message.otid ?: message.id, "reasoning_message", message.reasoning,
            )
            else -> Unit
        }
    }
}

private fun TimelineReducerInput.reduceApproval(message: ApprovalResponseMessage): TimelineReducerOutput {
    val reqId = message.approvalRequestId ?: return unchanged()
    val match = prev.matchingApprovalEvent(message) ?: return unchanged()
    if (match.approvalDecided) {
        hotPathTelemetry(
            "streamSubscriber.eventDeduped",
            "reason" attr "approvalAlreadyDecided",
            "approvalRequestId" attr reqId,
            "conversationId" attr prev.conversationId,
        )
        return unchanged()
    }
    return ingested(prev.replaceByServerId(match.decidedBy(message)), match.serverId)
}

private fun TimelineReducerInput.reduceStreamToolReturn(message: ToolReturnMessage): TimelineReducerOutput {
    val tcid = message.toolCallId
    hotPathTelemetry(
        "toolReturn.observed",
        "toolCallId" attr (tcid ?: "<null>"),
        "hasBody" attr (message.toolReturn.funcResponse?.isNotEmpty() == true),
        "timelineSize" attr prev.events.size,
    )
    if (tcid.isNullOrBlank()) return unchanged()
    val match = prev.events.firstOrNull { event ->
        event is TimelineEvent.Confirmed && event.toolCalls.any { it.effectiveId == tcid }
    } as? TimelineEvent.Confirmed
    if (match == null) {
        hotPathTelemetry(
            "toolReturn.noMatch",
            "toolCallId" attr tcid,
            "timelineSize" attr prev.events.size,
        )
        return parked(tcid, message)
    }
    val images = match.attachments.mergeIncomingImages(message.attachments)
    val updated = match.answeredBy(tcid, message, images)
    val body = updated.toolReturnContentByCallId.getValue(tcid)
    hotPathTelemetry(
        "toolReturn.attached",
        "serverId" attr match.serverId,
        "bodyLen" attr body.length,
    )
    return ingested(prev.replaceByServerId(updated), match.serverId, notification = message.notificationFor(match, body))
}

private fun TimelineReducerInput.reduceConversationFrame(): TimelineReducerOutput {
    val confirmed = frame.toTimelineEvent(position = prev.nextLocalPosition(), agentId = agentId)
    if (confirmed == null) {
        hotPathTelemetry(
            "streamSubscriber.toTimelineEventNull",
            "messageType" attr frame.messageType,
            "messageId" attr frame.id,
            "conversationId" attr prev.conversationId,
        )
        return unchanged()
    }

    val existing = prev.findByServerId(confirmed.serverId, confirmed.messageType)
        ?.takeIf { it.canMergeStreamFrame(confirmed) }
    if (existing != null) return mergeServerFrame(existing, confirmed)
    val otidMatch = prev.findByOtid(confirmed.otid) as? TimelineEvent.Confirmed
    if (otidMatch != null) return mergeOtidFrame(otidMatch, confirmed)

    // identityKeys always includes the raw otid. After this guard there cannot be
    // another assistant with that otid in this immutable timeline.
    if (isReplay(confirmed)) return unchanged()
    applyForwardGrowthMerge(prev, confirmed, prev.conversationId)?.let {
        return ingested(it.timeline, it.stableServerId)
    }
    applyObserverStreamPromotion(prev, confirmed, prev.conversationId)?.let {
        return ingested(it.timeline, it.stableServerId)
    }
    return appendFrame(confirmed)
}

private fun TimelineReducerInput.isReplay(confirmed: TimelineEvent.Confirmed): Boolean {
    if (prev.containsIdentityFor(confirmed)) {
        hotPathTelemetry(
            "streamSubscriber.eventDeduped",
            "reason" attr "semanticIdentitySeen",
            "serverId" attr confirmed.serverId,
            "messageType" attr frame.messageType,
            "conversationId" attr prev.conversationId,
        )
        return true
    }

    val prefixOrphanTarget = prev.findSameRunAssistantPrefixOrBlankTarget(confirmed)
    if (prefixOrphanTarget != null) {
        hotPathTelemetry(
            "streamSubscriber.assistantPrefixOrphanSkipped",
            "incomingServerId" attr confirmed.serverId,
            "existingServerId" attr prefixOrphanTarget.serverId,
            "runId" attr (confirmed.runId ?: "<null>"),
            "incomingLen" attr confirmed.content.length,
            "existingLen" attr prefixOrphanTarget.content.length,
            "conversationId" attr prev.conversationId,
        )
        return true
    }
    return false
}

private fun TimelineReducerInput.appendFrame(confirmed: TimelineEvent.Confirmed): TimelineReducerOutput {
    val (row, pending) = collectParkedReturns(confirmed)
    val next = prev.append(row).copy(liveCursor = confirmed.serverId)
    hotPathTelemetry(
        "streamSubscriber.ingested",
        "serverId" attr confirmed.serverId,
        "messageType" attr frame.messageType,
        "conversationId" attr prev.conversationId,
    )
    val mt = frame.messageType
    val notification = if (mt == "assistant_message" || mt == "tool_return_message") {
        PendingIngestNotification(confirmed.serverId, mt, confirmed.content.take(140).ifBlank { null })
    } else null
    return ingested(next, confirmed.serverId, pending, notification)
}

private fun TimelineReducerInput.mergeServerFrame(
    existing: TimelineEvent.Confirmed,
    confirmed: TimelineEvent.Confirmed,
): TimelineReducerOutput {
    val syntheticLiveToRealFinal = existing.hasIrohSyntheticRunId() && !confirmed.hasIrohSyntheticRunId()
    if (!syntheticLiveToRealFinal && existing.hasAlreadyIngestedStreamFrame(confirmed)) {
        hotPathTelemetry(
            "streamSubscriber.duplicateSeqSkipped",
            "serverId" attr confirmed.serverId,
            "messageType" attr frame.messageType,
            "existingSeqId" attr existing.seqId,
            "incomingSeqId" attr confirmed.seqId,
            "conversationId" attr prev.conversationId,
        )
        return unchanged()
    }
    val textMerge = mergeFrameText(existing, confirmed, syntheticLiveToRealFinal)
    val (merged, pending) = collectParkedReturns(existing.mergeDetails(confirmed, textMerge.text))
    val next = prev.replaceByServerId(merged).copy(liveCursor = confirmed.serverId)
    recordMerge(existing, confirmed, merged, textMerge)
    return ingested(next, confirmed.serverId, pending)
}

private fun TimelineReducerInput.mergeFrameText(
    existing: TimelineEvent.Confirmed,
    confirmed: TimelineEvent.Confirmed,
    promoted: Boolean,
): StreamTextMergeResult {
    val sequenced = existing.seqId != null && confirmed.seqId != null
    val forward = sequenced && confirmed.seqId > existing.seqId
    // Promotion with a higher sequence is still a forward delta. Otherwise
    // fence the terminal snapshot so an older final cannot drop trailing words.
    if (promoted && !forward) return mergeTerminalSettlementText(prev.conversationId, existing, confirmed)
    return mergeStreamText(
        existing = existing.content,
        incoming = confirmed.content,
        canUseSnapshotMerge = sequenced,
        incomingIsForwardDelta = !sequenced || forward,
        // Only stamped host frames are cumulative; SSE can reuse the same otid.
        isCumulativeStream = confirmed.textSeq > 0,
    )
}

private fun TimelineEvent.Confirmed.mergeDetails(
    confirmed: TimelineEvent.Confirmed,
    mergedText: String,
): TimelineEvent.Confirmed = confirmed.copy(
    content = mergedText,
    toolCalls = mergeCalls(confirmed.toolCalls),
    approvalDecided = approvalDecided || confirmed.approvalDecided,
    approvalDecision = approvalDecision ?: confirmed.approvalDecision,
    toolReturnContent = confirmed.toolReturnContent ?: toolReturnContent,
    toolReturnIsError = confirmed.toolReturnIsError || toolReturnIsError,
    toolReturnContentByCallId =
        (toolReturnContentByCallId + confirmed.toolReturnContentByCallId).toTimelinePersistentMap(),
    toolReturnIsErrorByCallId =
        (toolReturnIsErrorByCallId + confirmed.toolReturnIsErrorByCallId).toTimelinePersistentMap(),
    toolReturnTruncationByCallId =
        (toolReturnTruncationByCallId + confirmed.toolReturnTruncationByCallId).toTimelinePersistentMap(),
    approvalRequestId = confirmed.approvalRequestId ?: approvalRequestId,
    attachments = attachments.mergeIncomingImages(confirmed.attachments).toTimelinePersistentList(),
    source = source,
    seqId = latestSeqId(seqId, confirmed.seqId),
)

private fun TimelineEvent.Confirmed.mergeCalls(newCalls: PersistentList<ToolCall>): PersistentList<ToolCall> {
    if (toolCalls.isEmpty()) return newCalls
    if (newCalls.isEmpty()) return toolCalls
    val oldScore = toolCalls.count { !it.arguments.isNullOrBlank() }
    val newScore = newCalls.count { !it.arguments.isNullOrBlank() }
    if (newScore < oldScore) return toolCalls
    return preserveSettledToolCalls(toolCalls, newCalls, toolReturnContentByCallId)
}

private fun TimelineReducerInput.recordMerge(
    existing: TimelineEvent.Confirmed,
    confirmed: TimelineEvent.Confirmed,
    merged: TimelineEvent.Confirmed,
    textMerge: StreamTextMergeResult,
) {
    hotPathTelemetry(
        "streamSubscriber.merged",
        "serverId" attr confirmed.serverId,
        "messageType" attr frame.messageType,
        "existingType" attr existing.messageType.name,
        "oldLen" attr existing.content.length,
        "newLen" attr confirmed.content.length,
        "mergedLen" attr merged.content.length,
        "mergeBranch" attr textMerge.branch.name,
        "mergeGarbleRisk" attr textMerge.garbleRisk,
        "oldToolCalls" attr existing.toolCalls.size,
        "newToolCalls" attr confirmed.toolCalls.size,
        "mergedToolCalls" attr merged.toolCalls.size,
        "conversationId" attr prev.conversationId,
    )
    textMerge.defensiveTelemetryName()?.let { eventName ->
        hotPathTelemetry(
            eventName,
            "serverId" attr confirmed.serverId,
            "messageType" attr frame.messageType,
            "oldLen" attr existing.content.length,
            "newLen" attr confirmed.content.length,
            "mergedLen" attr merged.content.length,
            "conversationId" attr prev.conversationId,
        )
    }
}

private fun TimelineReducerInput.mergeOtidFrame(
    otidMatch: TimelineEvent.Confirmed,
    confirmed: TimelineEvent.Confirmed,
): TimelineReducerOutput {
    // Rotating backend ids with one stable otid are a single assistant stream.
    // Same-otid snapshots can be cumulative even in the absence of seq ids.
    val bothAssistant = otidMatch.messageType == TimelineMessageType.ASSISTANT &&
        confirmed.messageType == TimelineMessageType.ASSISTANT
    val merge = if (bothAssistant) {
        mergeStreamText(
            existing = otidMatch.content,
            incoming = confirmed.content,
            canUseSnapshotMerge = true,
            incomingIsForwardDelta = otidMatch.seqId == null || confirmed.seqId == null ||
                confirmed.seqId > otidMatch.seqId,
            // h30cy: for monotonic forward incremental tokens, a
            // prefix/suffix byte coincidence is new text, not a stale resend;
            // true cumulative snapshots still route to CUMULATIVE above.
            incrementalForwardAppend = true,
            isCumulativeStream = true,
        )
    } else null
    if (merge != null && merge.text != otidMatch.content) {
        val merged = otidMatch.copy(
            content = merge.text,
            seqId = latestSeqId(otidMatch.seqId, confirmed.seqId),
            runId = promoteRunId(otidMatch.runId, confirmed.runId),
        )
        // Retain the row id but advance reconciliation past the incoming chunk.
        val next = prev.replaceByServerId(merged).copy(liveCursor = confirmed.serverId)
        hotPathTelemetry(
            "streamSubscriber.otidCumulativeMerged",
            "otid" attr confirmed.otid,
            "serverId" attr otidMatch.serverId,
            "incomingServerId" attr confirmed.serverId,
            "oldLen" attr otidMatch.content.length,
            "newLen" attr confirmed.content.length,
            "mergedLen" attr merge.text.length,
            "mergeBranch" attr merge.branch.name,
            "conversationId" attr prev.conversationId,
        )
        return ingested(next, otidMatch.serverId)
    }
    hotPathTelemetry(
        "streamSubscriber.eventDeduped",
        "reason" attr "otidSeen",
        "otid" attr confirmed.otid,
        "conversationId" attr prev.conversationId,
    )
    return unchanged()
}

private fun StreamTextMergeResult.defensiveTelemetryName(): String? = when (branch) {
    StreamTextMergeBranch.CUMULATIVE -> "streamSubscriber.cumulativeSnapshotReplaced"
    StreamTextMergeBranch.STALE -> "streamSubscriber.staleFrameDropped"
    StreamTextMergeBranch.SUFFIX_DUPLICATE -> "streamSubscriber.endsWithDropped"
    // letta-mobile-k9y5d: surface snapshot collisions resolved by keeping the
    // longer text so the replay-garble path stays observable in telemetry.
    StreamTextMergeBranch.SNAPSHOT_CONFLICT -> "streamSubscriber.snapshotConflictKeptLonger"
    StreamTextMergeBranch.SNAPSHOT_REWRITE -> "streamSubscriber.snapshotRewriteReplaced"
    StreamTextMergeBranch.EMPTY_INCOMING,
    StreamTextMergeBranch.EQUAL,
    StreamTextMergeBranch.APPEND -> null
}

internal fun hotPathTelemetry(
    name: String,
    vararg attrs: TelemetryAttribute,
) {
    if (!Telemetry.isChatHotPathDebugEnabled()) return
    Telemetry.event(
        "TimelineSync",
        name,
        *attrs,
        level = Telemetry.Level.DEBUG,
    )
}

private fun TimelineEvent.Confirmed.canMergeStreamFrame(
    incoming: TimelineEvent.Confirmed,
): Boolean {
    val existingRunId = runId?.takeIf { it.isNotBlank() }
    val incomingRunId = incoming.runId?.takeIf { it.isNotBlank() }
    if (existingRunId != null && incomingRunId != null) {
        return existingRunId == incomingRunId || (existingRunId.isIrohSyntheticRunId() && !incomingRunId.isIrohSyntheticRunId())
    }
    return true
}

private fun TimelineEvent.Confirmed.hasIrohSyntheticRunId(): Boolean =
    runId?.takeIf { it.isNotBlank() }?.isIrohSyntheticRunId() == true

/**
 * The single canonical predicate for "is this a
 * client-synthesized Iroh run-id placeholder" shared by BOTH the stream reducer
 * and the reconcile seam ([TimelineSyncReconcile]) so their classification can
 * never drift. The Iroh transport stamps throwaway placeholders under TWO
 * prefixes — the send/stream path uses `iroh-run-*`
 * (IrohChannelTransport.kt:687) and the passive OBSERVER projection path uses
 * `iroh-observer-run-*` (IrohChannelTransport.kt:414). Both are superseded by
 * the real server run id, so both must classify as synthetic.
 *
 * This is a pure downstream CLASSIFICATION helper — it inspects already-stamped
 * ids and never changes how or when they are stamped. The transport's own
 * abort/promote predicate (IrohChannelTransport.kt, jvmAndAndroid) is
 * intentionally kept separate: it only ever evaluates an `ActiveTurn` run id
 * (always born `iroh-run-*` in `send`), and observer ids can never reach it.
 */
internal val IROH_SYNTHETIC_RUN_ID_PREFIXES = listOf("iroh-run-", ObserverStreamPromotionPolicy.OBSERVER_RUN_ID_PREFIX)

internal fun String.isIrohSyntheticRunId(): Boolean =
    IROH_SYNTHETIC_RUN_ID_PREFIXES.any { startsWith(it) }

/**
 * When an otid-matched cumulative chunk arrives carrying the real server run
 * id after the row was created under a synthetic `iroh-run-*` id, adopt the
 * real id so run-scoped grouping/collapse keys on it. Otherwise keep the
 * existing id (never regress a real id back to a synthetic one, and never
 * clobber with a blank incoming id).
 */
internal fun promoteRunId(existing: String?, incoming: String?): String? {
    val existingRunId = existing?.takeIf { it.isNotBlank() }
    val incomingRunId = incoming?.takeIf { it.isNotBlank() } ?: return existingRunId
    if (existingRunId == null) return incomingRunId
    return if (existingRunId.isIrohSyntheticRunId() && !incomingRunId.isIrohSyntheticRunId()) {
        incomingRunId
    } else {
        existingRunId
    }
}

private fun String?.isCompatibleAssistantPrefixRunId(other: String): Boolean {
    val thisRunId = this?.takeIf { it.isNotBlank() } ?: return false
    if (thisRunId == other) return true
    val thisIsIrohFamily = thisRunId.isIrohSyntheticRunId() || thisRunId.startsWith("local-run-")
    val otherIsIrohFamily = other.isIrohSyntheticRunId() || other.startsWith("local-run-")
    return thisIsIrohFamily && otherIsIrohFamily
}

private fun Timeline.findSameRunAssistantPrefixOrBlankTarget(
    incoming: TimelineEvent.Confirmed,
): TimelineEvent.Confirmed? {
    if (incoming.messageType != TimelineMessageType.ASSISTANT) return null
    val incomingRunId = incoming.runId?.takeIf { it.isNotBlank() } ?: return null
    val incomingText = incoming.content.trim()
    return events
        .asSequence()
        .filterIsInstance<TimelineEvent.Confirmed>()
        .firstOrNull { it.isReplayTarget(incoming, incomingRunId, incomingText) }
}

private fun TimelineEvent.Confirmed.isReplayTarget(
    incoming: TimelineEvent.Confirmed,
    incomingRunId: String,
    incomingText: String,
): Boolean {
    if (messageType != TimelineMessageType.ASSISTANT || serverId == incoming.serverId) return false
    if (hasDifferentStampedLogicalId(incoming)) return false
    val existingRunId = runId?.takeIf { it.isNotBlank() }
    if (existingRunId != null) {
        if (!existingRunId.isCompatibleAssistantPrefixRunId(incomingRunId)) return false
        // Preserve a one-character first token of a genuine post-tool continuation.
        if (incoming.seqId == 1 && incomingText.length <= 1) return false
    }
    return content.trim().containsAssistantReplayPrefix(incomingText)
}

private fun TimelineEvent.Confirmed.hasDifferentStampedLogicalId(incoming: TimelineEvent.Confirmed): Boolean =
    textSeq > 0 && incoming.textSeq > 0 && logicalId != incoming.logicalId

private fun String.containsAssistantReplayPrefix(incomingText: String): Boolean =
    isNotBlank() && (incomingText.isBlank() ||
        (length > incomingText.length && startsWith(incomingText)))

/**
 * When a cursor re-emit or hydration backfill
 * replaces `oldCalls` with `newCalls` (the arg-score-wins branch used by
 * the incoming chat frame), preserve any `oldCalls` entry whose
 * `effectiveId` already has an entry in `existing.toolReturnContentByCallId`.
 * Without this, the projection layer at
 * `TimelineEventToUiMessage.toUiToolCall` reads
 * `ev.toolReturnContentByCallId[callId]` and gets `null` for calls whose
 * id was rotated server-side during a re-emit — the tool card flips
 * back to "Running" (status derived from a now-null result) until the
 * next tool_return frame arrives. Prepending the old (settled) call is
 * the cheapest invariant that survives both re-emit shapes:
 *
 *   - same effectiveId → no-op (newCalls already contains the entry)
 *   - rotated effectiveId (rare but observed) → kept in the list so the
 *     projection keeps its existing map lookup intact.
 *
 * Returned list order: the new calls first (so the projection surface
 * stays consistent with the rest of the chat), with any preserved
 * settled calls appended at the tail. toolReturnContentByCallId is
 * keyed by callId and is order-insensitive, so the projection sees the
 * same `result` either way.
 */
private fun preserveSettledToolCalls(
    oldCalls: List<ToolCall>,
    newCalls: List<ToolCall>,
    settledByCallId: PersistentMap<String, String>,
): PersistentList<ToolCall> {
    if (settledByCallId.isEmpty()) return newCalls.toPersistentList()
    val newIds = newCalls.mapTo(mutableSetOf()) { it.effectiveId.takeIf(String::isNotBlank) ?: "" }
    val preserved = oldCalls.filter { call ->
        val id = call.effectiveId.takeIf(String::isNotBlank) ?: return@filter false
        id in settledByCallId && id !in newIds
    }
    if (preserved.isEmpty()) return newCalls.toPersistentList()
    return (newCalls + preserved).toPersistentList()
}

/**
 * Attach any tool_return frames that arrived before their tool_call frame.
 */
internal fun applyPendingToolReturns(
    ev: TimelineEvent.Confirmed,
    pendingToolReturnsByCallId: LinkedHashMap<String, ToolReturnMessage>,
): TimelineEvent.Confirmed {
    if (ev.messageType != TimelineMessageType.TOOL_CALL || ev.toolCalls.isEmpty()) return ev
    val matchingReturns = ev.takeMatchingPendingReturns(pendingToolReturnsByCallId)
    if (matchingReturns.isEmpty()) return ev
    // letta-mobile-fe51r: shared fold keeps projected previews from
    // clobbering full bodies and tracks truncation markers per call id.
    val fold = foldToolReturnBodies(ev.toolReturnContentByCallId, ev.toolReturnTruncationByCallId, matchingReturns)
    val returnIsErrorByCallId = ev.toolReturnIsErrorByCallId + matchingReturns.associate { (callId, toolReturn) ->
        callId to (toolReturn.isErr == true || toolReturn.status == "error")
    }
    Telemetry.event(
        "TimelineSync", "toolReturn.attachedPending",
        "serverId" attr ev.serverId,
        "count" attr matchingReturns.size,
    )
    val answered = matchingReturns.mapTo(mutableSetOf()) { it.first }
    return ev.copy(
        approvalDecided = ev.approvalDecided || ev.willCompleteWith(answered),
        toolReturnContentByCallId = fold.contentByCallId.toTimelinePersistentMap(),
        toolReturnIsErrorByCallId = returnIsErrorByCallId.toTimelinePersistentMap(),
        toolReturnTruncationByCallId = fold.truncationByCallId.toTimelinePersistentMap(),
        attachments = ev.attachments.mergeIncomingImages(
            matchingReturns.flatMap { (_, toolReturn) -> toolReturn.attachments },
        ).toTimelinePersistentList(),
    ).withRowReturnOfFirstCall(answered)
}
