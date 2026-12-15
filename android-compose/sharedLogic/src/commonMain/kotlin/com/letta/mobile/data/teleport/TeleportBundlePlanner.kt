package com.letta.mobile.data.teleport

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** A related writer selected from the local tree and the root's own links. */
internal data class TeleportReplicaRef(val agentId: String, val relation: TeleportRelation)

/** Reads under the source's moving gate. Missing or ambiguous evidence is represented by null. */
internal interface TeleportBundleSource {
    suspend fun sessionTree(key: TeleportKey): TeleportSessionTree?

    /** Wait for these dispatches to finish on their existing holders. Never cancel a turn to meet the deadline. */
    suspend fun awaitFinished(running: Set<TeleportRuntimeScope>): Boolean

    /** Capture only after the drain. The caller must hold the same quiesce fence through handoff and checkpoint. */
    suspend fun capture(key: TeleportKey, drained: TeleportSessionTree): TeleportCheckpoint?

    /** The canonical tip and the related content at that exact tip, read together. */
    suspend fun atTip(owner: TeleportReplicaRef): TeleportReplica?
}

/** Plan H-1 before checkpointing. A timeout or missing evidence leaves the source in charge of aborting the move. */
internal suspend fun planTeleportBundle(
    key: TeleportKey,
    source: TeleportBundleSource,
    remaining: Duration,
): TeleportBundleManifest? = withTimeoutOrNull(remaining) {
    val drained = source.drain(key) ?: return@withTimeoutOrNull null
    val snapshot = source.capture(key, drained)?.takeIf { it.tree == drained } ?: return@withTimeoutOrNull null
    snapshot.manifest(key) { source.atTip(it) }
}

private suspend fun TeleportBundleSource.drain(key: TeleportKey): TeleportSessionTree? {
    val waited = mutableSetOf<TeleportRuntimeScope>()
    while (true) {
        currentCoroutineContext().ensureActive()
        val tree = sessionTree(key)
        val selection = tree?.select(key) ?: return null
        if (!selection.finished(waited)) return null
        if (selection.running.isEmpty()) return tree
        if (!awaitFinished(selection.running)) return null
        waited.addAll(selection.running)
    }
}

/** A dispatch cannot disappear, switch owners or remain active after its holder reports completion. */
private fun TeleportSelection.finished(waited: Set<TeleportRuntimeScope>): Boolean {
    val selected = nodes.associate { it.session.id to it.session.agentId }
    return waited.all { it !in running && selected[it.conversationId] == it.agentId }
}

private fun TeleportCheckpoint.readySelection(expected: TeleportKey): TeleportSelection? {
    val selection = tree.select(key) ?: return null
    if (!matchesScope(expected) || !validApprovals()) return null
    if (!memfs.valid() || !transcript.valid()) return null
    return selection.takeIf { it.running.isEmpty() }
}

private fun TeleportCheckpoint.matchesScope(expected: TeleportKey): Boolean {
    if (key != expected) return false
    val identifiers = listOf(key.teleportId, key.agentId, key.conversationId)
    if (identifiers.any { it.isBlank() }) return false
    return linkedAgentIds.none { it.isBlank() || it == key.agentId }
}

private fun TeleportCheckpoint.validApprovals(): Boolean {
    val approvals = pendingApprovalToolCallIds
    return approvals.none { it.isBlank() } && approvals.distinct().size == approvals.size
}

internal suspend fun TeleportCheckpoint.manifest(
    expected: TeleportKey,
    read: suspend (TeleportReplicaRef) -> TeleportReplica?,
): TeleportBundleManifest? {
    val selection = readySelection(expected) ?: return null
    val replicas = selection.replicas(linkedAgentIds, read) ?: return null
    val conversations = selection.conversations(transcript, replicas) ?: return null
    return TeleportBundleManifest(
        teleportId = key.teleportId,
        agentId = key.agentId,
        conversationId = key.conversationId,
        memfs = memfs,
        conversations = conversations,
        relatedAgents = selection.relatedAgents(replicas),
        closure = TeleportClosure(TELEPORT_MAX_DEPTH, selection.truncated),
        pendingApprovalToolCallIds = pendingApprovalToolCallIds.toList(),
    )
}

private fun TeleportSelection.relatedAgents(replicas: Map<String, TeleportReplica>): List<TeleportRelatedAgent> =
    replicas.map { (agent, replica) ->
        TeleportRelatedAgent(agent, reference(agent).relation, replica.logSeq, replica.memfs)
    }

private fun TeleportSelection.reference(agent: String): TeleportReplicaRef {
    val relation = if (agent in dispatched) TeleportRelation.SUBAGENT else TeleportRelation.LINKED
    return TeleportReplicaRef(agent, relation)
}

/** Read each related agent once, even for multiple conversations. A link contributes only that agent's memory. */
private suspend fun TeleportSelection.replicas(
    links: Set<String>,
    read: suspend (TeleportReplicaRef) -> TeleportReplica?,
): Map<String, TeleportReplica>? {
    val agents = nodes.filter { it.depth == 1 }.mapTo(linkedSetOf()) { it.session.agentId }
    agents.addAll(links.sorted())
    agents.addAll(dispatched)
    val replicas = linkedMapOf<String, TeleportReplica>()
    for (agent in agents) {
        val replica = read(reference(agent)) ?: return null
        if (replica.agentId != agent || !replica.memfs.valid()) return null
        replicas[agent] = replica
    }
    return replicas
}

private fun TeleportSelection.conversations(
    root: TeleportTranscript,
    replicas: Map<String, TeleportReplica>,
): List<TeleportConversation>? {
    return nodes.map { (session, depth) ->
        val transcript = if (depth == 0) root else replicas[session.agentId]?.transcripts?.get(session.id)
        if (transcript == null || !transcript.valid()) return null
        TeleportConversation(
            agentId = session.agentId,
            conversationId = session.id,
            parentConversationId = session.parentId.takeIf { depth != 0 },
            depth = depth,
            messageCount = transcript.messageCount,
            lastMessageId = transcript.lastMessageId,
            sha256 = transcript.sha256,
        )
    }
}
