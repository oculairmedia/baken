package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId

/**
 * Required host admission for one verified human and host. Implementations must throw on missing
 * identity, unavailable policy or denial, and revalidate current scope/ACL on every call. A successful
 * canvas check includes existence and read access. Authentication flags and client actor fields are
 * not identity sources. No permissive policy is supplied by the file authority.
 *
 * Checks may run while a storage transaction is locked; they must not reenter this authority.
 */
interface CanvasMountAccessPolicy {
    /** Requires the bound principal's current access to this conversation and its owning agent. */
    suspend fun requireConversationAccess(conversationId: ConversationId)

    /** Requires the bound principal's current access to this agent. */
    suspend fun requireAgentAccess(agentId: AgentId)

    /** Requires the bound principal's current read access to the actual semantic canvas. */
    suspend fun requireCanvasAccess(canvasId: CanvasId)
}
