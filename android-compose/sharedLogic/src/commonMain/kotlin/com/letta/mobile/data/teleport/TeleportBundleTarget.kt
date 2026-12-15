package com.letta.mobile.data.teleport

/** Target reads are independent of the received manifest. This interface cannot move a related agent's writer. */
internal interface TeleportBundleTarget {
    /** The staged root at the handoff checkpoint, available only after the whole-agent placement verify passes. */
    suspend fun verifiedCheckpoint(key: TeleportKey): TeleportCheckpoint?

    /** Fetch or read the canonical replica at exactly this sequence. A newer snapshot cannot substitute for it. */
    suspend fun atSequence(pin: TeleportRelatedAgent): TeleportReplica?
}

/** An additional check before P-33 reports verified. Failure must prevent the source from sealing. */
internal suspend fun verifyTeleportBundle(
    key: TeleportKey,
    handoff: String,
    target: TeleportBundleTarget,
): Boolean {
    val bundle = TeleportBundleManifest.decode(handoff)?.takeIf { it.key == key } ?: return false
    val checkpoint = target.verifiedCheckpoint(key) ?: return false
    val requested = bundle.relatedAgents.associateBy { it.agentId }
    val observed = checkpoint.manifest(key) { agent ->
        // Only the independently selected closure can cause a fetch, never a foreign agent added to H-1.
        requested[agent.agentId]?.takeIf { it.relation == agent.relation }?.let { request ->
            target.atSequence(request)?.takeIf { it.logSeq == request.logSeq }
        }
    } ?: return false
    return observed.comparable() == bundle.comparable()
}

/** Hashes, scope, parentage, pins, truncation and approvals matter. Count and last ID are display hints only. */
private fun TeleportBundleManifest.comparable(): TeleportBundleManifest = copy(
    memfs = memfs.canonical(),
    conversations = conversations.map { it.copy(messageCount = 0, lastMessageId = null) }.sortedBy { it.conversationId },
    relatedAgents = relatedAgents.map { it.copy(memfs = it.memfs.canonical()) }.sortedBy { it.agentId },
    pendingApprovalToolCallIds = pendingApprovalToolCallIds.sorted(),
)
