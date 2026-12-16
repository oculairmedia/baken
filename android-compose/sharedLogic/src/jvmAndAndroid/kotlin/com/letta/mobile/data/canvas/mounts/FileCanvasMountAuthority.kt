package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.canvas.library.CanvasMountAuthority
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId
import java.io.File

/**
 * Host-owned JVM/Android mount sidecar beneath an existing local backend directory. The mandatory
 * [access] is bound by a trusted host to one verified human; this class supplies no connection
 * principal mapping, RPC registration or capability advertisement.
 *
 * Every transaction rereads the file under process and interprocess locks. Mutations acknowledge
 * only after forced contents, atomic replacement and directory force. Even an existing bind winner
 * is persisted through that barrier, so a retry settles an earlier ambiguous replacement. Storage
 * failures and cancellation propagate; no stale cache or empty-state recovery can erase a write.
 */
class FileCanvasMountAuthority internal constructor(
    private val store: CanvasMountFileStore,
    private val access: CanvasMountAccessPolicy,
) : CanvasMountAuthority {
    /** Uses `meridian/canvas-mounts/v1.json` within this host's existing backend directory. */
    constructor(localBackendDir: File, access: CanvasMountAccessPolicy) :
        this(CanvasMountFileStore(localBackendDir), access)

    override suspend fun readBinding(conversationId: ConversationId): CanvasId? =
        read(CONVERSATION_BINDINGS, conversationId.value) { access.requireConversationAccess(conversationId) }

    override suspend fun readDefault(agentId: AgentId): CanvasId? =
        read(AGENT_DEFAULTS, agentId.value) { access.requireAgentAccess(agentId) }

    override suspend fun bindIfAbsent(conversationId: ConversationId, proposed: CanvasId): CanvasId =
        write(CONVERSATION_BINDINGS, conversationId.value, proposed, onlyIfAbsent = true) {
            access.requireConversationAccess(conversationId)
        }

    override suspend fun replaceBinding(conversationId: ConversationId, canvasId: CanvasId) {
        write(CONVERSATION_BINDINGS, conversationId.value, canvasId, onlyIfAbsent = false) {
            access.requireConversationAccess(conversationId)
        }
    }

    override suspend fun setDefault(agentId: AgentId, canvasId: CanvasId) {
        write(AGENT_DEFAULTS, agentId.value, canvasId, onlyIfAbsent = false) { access.requireAgentAccess(agentId) }
    }

    private suspend fun read(table: String, key: String, requireScope: suspend () -> Unit): CanvasId? {
        require(key.isNotBlank()) { "Mount scope must not be blank" }
        requireScope()
        val result = store.read { state ->
            requireScope()
            state.canvas(table, key).also { it?.let { id -> access.requireCanvasAccess(id) } }
        }
        requireScope()
        result?.let { access.requireCanvasAccess(it) }
        return result
    }

    private suspend fun write(
        table: String,
        key: String,
        proposed: CanvasId,
        onlyIfAbsent: Boolean,
        requireScope: suspend () -> Unit,
    ): CanvasId {
        require(key.isNotBlank() && proposed.value.isNotBlank()) { "Mount identities must not be blank" }
        requireScope()
        access.requireCanvasAccess(proposed)
        val result = store.update(
            transform = { state ->
                requireScope()
                access.requireCanvasAccess(proposed)
                val winner = if (onlyIfAbsent) state.canvas(table, key) ?: proposed else proposed
                access.requireCanvasAccess(winner)
                state.withCanvas(table, key, winner) to winner
            },
            beforeReplace = { winner ->
                requireScope()
                access.requireCanvasAccess(proposed)
                access.requireCanvasAccess(winner)
            },
        )
        requireScope()
        access.requireCanvasAccess(result)
        return result
    }
}
