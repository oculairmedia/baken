package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.mailbox.MailboxParticipant
import com.letta.mobile.data.mailbox.MailboxMessageId
import com.letta.mobile.data.mailbox.MailboxContextId
import com.letta.mobile.data.mailbox.AgentMailboxStore
import com.letta.mobile.data.mailbox.MailItem
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.AgentIdNamespace
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Host routes for durable agent mailbox reads and recipient claims. */
private const val LIST = "mailbox.list"
private const val READ = "mailbox.read"
private const val CLAIM = "mailbox.claim"
internal val mailboxMethods: Set<String> = setOf(LIST, READ, CLAIM)

internal fun registerMailboxHandlers(router: AdminRpcRouter, store: AgentMailboxStore) {
    router.registerScoped(LIST) { params, context ->
        val agentId = MailboxParticipant(params.requireParam(AGENT_ID))
        requireMailboxAccess(context, agentId)
        val folder = params.requireParam(FOLDER)
        val beforeSeq = param(params, BEFORE_SEQ)?.toLongOrNull()
            ?: if (params?.containsKey(BEFORE_SEQ.value) == true) adminError("before_seq must be an integer") else null
        val limit = param(params, LIMIT)?.toIntOrNull()
            ?: if (params?.containsKey(LIMIT.value) == true) adminError("limit must be an integer") else 100
        if (limit !in 1..100) adminError("limit must be between 1 and 100")
        if (folder !in FOLDERS) adminError("folder must be inbox, sent, or awaiting")
        buildJsonObject { put("items", JsonArray(store.list(agentId, folder, beforeSeq, limit).map(::wire))) }
    }
    router.registerScoped(READ) { params, context ->
        val agentId = MailboxParticipant(params.requireParam(AGENT_ID))
        requireMailboxAccess(context, agentId)
        val item = store.read(
            agentId,
            MailboxMessageId(params.requireParam(MSG_ID)),
            MailboxParticipant(params.requireParam(FROM_AGENT_ID),
        ))
            ?: adminError("mailbox item not found")
        wire(item)
    }
    router.registerScoped(CLAIM) { params, context ->
        val agentId = MailboxParticipant(params.requireParam(AGENT_ID))
        requireMailboxAccess(context, agentId)
        val handlingConversationId = MailboxContextId(params.requireParam(HANDLING_CONVERSATION_ID))
        if (!context.canAccessConversation(handlingConversationId.value)) {
            adminError("forbidden: conversation not in this device's scope")
        }
        val msgId = MailboxMessageId(params.requireParam(MSG_ID))
        val fromAgentId = MailboxParticipant(params.requireParam(FROM_AGENT_ID))
        // Scope proves the peer may see the conversation; ownership binds that conversation to this mailbox agent.
        val owner = router.recordedOwnerOf(com.letta.mobile.data.model.ConversationId(handlingConversationId.value))
        if (owner != agentId.value) adminError("forbidden: conversation is not owned by mailbox agent")
        router.requireClaimWriter(context, agentId, handlingConversationId)
        val claimed = store.claim(agentId, msgId, fromAgentId, handlingConversationId)
        if (!claimed) adminError("mailbox item not found or already claimed")
        buildJsonObject { put("claimed", true) }
    }
}

private suspend fun AdminRpcRouter.requireClaimWriter(
    context: AdminRpcRequestContext,
    recipient: MailboxParticipant,
    conversation: MailboxContextId,
) {
    val gate = triggerRefusal ?: return
    val agent = AgentId(AgentIdNamespace.normalizeToBareId(recipient.value))
    context.requireCurrentClaimAccess(recipient, conversation)
    val refusal = gate(agent)
    context.requireCurrentClaimAccess(recipient, conversation)
    val owner = currentOwnerOf(com.letta.mobile.data.model.ConversationId(conversation.value))
    if (owner != recipient.value) adminError(AgentScopeGuard.DENIED)
    context.requireCurrentClaimAccess(recipient, conversation)
    val denied = refusal ?: gate(agent)
    currentCoroutineContext().ensureActive()
    context.requireCurrentClaimAccess(recipient, conversation)
    if (denied != null) adminError(denied)
}

private fun AdminRpcRequestContext.requireCurrentClaimAccess(
    recipient: MailboxParticipant,
    conversation: MailboxContextId,
) {
    val refresh = refreshFromConnection
    val live = if (refresh == null) this else refresh() ?: adminError(AgentScopeGuard.DENIED)
    if (live.authenticatedEndpointId != authenticatedEndpointId || live.pairedDevice != pairedDevice ||
        !live.canAccessConversation(conversation.value) ||
        !IrohPeerCapabilities.isAllowed(grantedCapabilities, IrohPeerCapabilities.ADMIN_FULL) ||
        !IrohPeerCapabilities.isAllowed(live.grantedCapabilities, IrohPeerCapabilities.ADMIN_FULL)
    ) adminError(AgentScopeGuard.DENIED)
    requireMailboxAccess(live, recipient)
}

private fun requireMailboxAccess(context: AdminRpcRequestContext, agentId: MailboxParticipant) {
    if (!context.authenticated) adminError("unauthorized")
    if (context.authorizedAgentIds?.contains(agentId.value) == false) adminError(AgentScopeGuard.DENIED)
}

private fun wire(item: MailItem): JsonObject = buildJsonObject {
    put("seq", item.seq)
    put("msgId", item.msgId)
    put("threadId", item.threadId)
    put("fromAgentId", item.fromAgentId)
    put("toAgentId", item.toAgentId)
    put("body", item.body)
    put("ts", item.ts)
    put("state", item.state)
    item.originConversationId?.let { put("originConversationId", it) }
    item.handlingConversationId?.let { put("handlingConversationId", it) }
    item.replyTo?.let { put("replyTo", it) }
}

private val AGENT_ID = AdminParamKey("agentId")
private val FOLDER = AdminParamKey("folder")
private val BEFORE_SEQ = AdminParamKey("beforeSeq")
private val LIMIT = AdminParamKey("limit")
private val MSG_ID = AdminParamKey("msgId")
private val FROM_AGENT_ID = AdminParamKey("fromAgentId")
private val HANDLING_CONVERSATION_ID = AdminParamKey("handlingConversationId")
private val FOLDERS = setOf("inbox", "sent", "awaiting")
