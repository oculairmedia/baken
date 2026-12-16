package com.letta.mobile.data.timeline

import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Terminal-only integration. Other families are explicitly unavailable, never silently inserted. */
class TerminalEngineEvidenceAdapter(
    private val scope: TimelineScope,
    private val project: (TimelineEvent.Confirmed) -> UiMessage,
    private val maxBodyBytes: Long = 2L * 1024 * 1024,
) : TimelineEvidencePort {
    private val json = Json

    override suspend fun merge(transaction: TimelineStoreTransaction, incoming: TimelineRemoteRecord): TimelineEvidenceDecision {
        val event = incoming.message.toTimelineEvent(0.0, scope.agentId)
            ?: return TimelineEvidenceDecision.Unavailable("Unsupported opaque record")
        if (event.messageType != TimelineMessageType.ASSISTANT) {
            return TimelineEvidenceDecision.Unavailable("Nonterminal evidence family not installed")
        }
        val checkpoint = transaction.evidence(incoming.identity)
            ?: return TimelineEvidenceDecision.Unavailable("Terminal ownership absent; insertion policy not installed")
        val owner = json.decodeFromString<TerminalOwnershipEvidence>(checkpoint.decodeToString())
        val result = mergeOwnedTerminal(scope, owner, event, maxBodyBytes) { requestedScope, _, limit ->
            check(requestedScope == scope)
            transaction.body(incoming.identity, limit)
        }
        return when (result) {
            is TerminalEvidenceDecision.Changed -> TimelineEvidenceDecision.Write(TimelineCanonicalRecord(
                incoming, result.event, project(result.event), result.event.messageType.name,
                json.encodeToString(TerminalOwnershipEvidence.checkpoint(scope, result.event)).encodeToByteArray(),
            ))
            TerminalEvidenceDecision.Unchanged -> TimelineEvidenceDecision.Unchanged
            is TerminalEvidenceDecision.Unavailable -> TimelineEvidenceDecision.Unavailable(result.reason)
        }
    }
}
