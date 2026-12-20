package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.model.RunId

internal fun TimelineEvent.Confirmed.canMergeStreamFrame(
    incoming: TimelineEvent.Confirmed,
): Boolean {
    val existingRunId = runId?.takeIf { it.isNotBlank() }
    val incomingRunId = incoming.runId?.takeIf { it.isNotBlank() }
    if (existingRunId == null || incomingRunId == null) return true
    if (existingRunId == incomingRunId) return true
    return existingRunId.isIrohSyntheticRunId() && !incomingRunId.isIrohSyntheticRunId()
}

internal fun TimelineEvent.Confirmed.hasIrohSyntheticRunId(): Boolean =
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

internal fun Timeline.findSameRunAssistantPrefixOrBlankTarget(
    incoming: TimelineEvent.Confirmed,
): TimelineEvent.Confirmed? {
    if (incoming.messageType != TimelineMessageType.ASSISTANT) return null
    val incomingRunId = incoming.runId?.takeIf { it.isNotBlank() }?.let(::RunId) ?: return null
    val incomingText = incoming.content.trim()
    return events
        .asSequence()
        .filterIsInstance<TimelineEvent.Confirmed>()
        .firstOrNull { it.isReplayTarget(incoming, incomingRunId, incomingText) }
}

private fun TimelineEvent.Confirmed.isReplayTarget(
    incoming: TimelineEvent.Confirmed,
    incomingRunId: RunId,
    incomingText: String,
): Boolean {
    if (messageType != TimelineMessageType.ASSISTANT || serverId == incoming.serverId) return false
    if (hasDifferentStampedLogicalId(incoming)) return false
    val existingRunId = runId?.takeIf { it.isNotBlank() }
    if (existingRunId != null && !existingRunId.isCompatibleAssistantPrefixRunId(incomingRunId.value)) return false
    // Preserve a one-character first token of a genuine post-tool continuation.
    val continuation = existingRunId != null && incoming.isFirstToken(incomingText)
    return !continuation && content.trim().containsAssistantReplayPrefix(incomingText)
}

private fun TimelineEvent.Confirmed.isFirstToken(trimmedText: String): Boolean =
    seqId == 1 && trimmedText.length <= 1

private fun TimelineEvent.Confirmed.hasDifferentStampedLogicalId(incoming: TimelineEvent.Confirmed): Boolean =
    textSeq > 0 && incoming.textSeq > 0 && logicalId != incoming.logicalId

private fun String.containsAssistantReplayPrefix(incomingText: String): Boolean =
    when {
        isBlank() -> false
        incomingText.isBlank() -> true
        else -> length > incomingText.length && startsWith(incomingText)
    }
