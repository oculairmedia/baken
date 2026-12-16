package com.letta.mobile.data.canvas.library

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId

/**
 * Host-owned semantic canvas bindings, scoped to one host and its current authenticated human.
 * Every operation must authorize that principal, the conversation/agent scope and the actual
 * canvas on the host. Client ACL checks are additional read checks, never grants. Missing authority
 * must remain unavailable; implementations must not substitute client preferences or document
 * provenance. Null reads mean an authorized absence, never a failed read or denied access.
 *
 * Mutations return only after durable host acknowledgement. [bindIfAbsent] is atomic across all
 * clients and returns the authoritative winner, including when another client already bound it.
 * [replaceBinding] changes only that conversation. [setDefault] changes only future resolutions of
 * unbound conversations; it never rewrites bindings, remounts sessions or edits documents.
 * The concrete storage schema and transport are supplied by the host, not this contract.
 */
interface CanvasMountAuthority {
    /** Reads this conversation's explicit binding; denial and storage failures must throw. */
    suspend fun readBinding(conversationId: ConversationId): CanvasId?

    /** Reads the agent default without granting access to its canvas. */
    suspend fun readDefault(agentId: AgentId): CanvasId?

    /** Durably inserts only when absent and returns the stored winner, never the losing proposal. */
    suspend fun bindIfAbsent(conversationId: ConversationId, proposed: CanvasId): CanvasId

    /** Durably replaces this conversation's binding after host authorization. */
    suspend fun replaceBinding(conversationId: ConversationId, canvasId: CanvasId)

    /** Explicitly updates the agent default without changing any conversation binding. */
    suspend fun setDefault(agentId: AgentId, canvasId: CanvasId)
}
