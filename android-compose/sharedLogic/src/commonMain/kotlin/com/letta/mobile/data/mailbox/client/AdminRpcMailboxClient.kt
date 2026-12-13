package com.letta.mobile.data.mailbox.client

import com.letta.mobile.data.mailbox.MailItem
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Shared client for the host's `mailbox.list/read/claim` RPCs. */
class AdminRpcMailboxClient(
    private val rpc: AdminRpcInvoker,
    private val json: Json = LettaJson.adminRpc,
) {
    suspend fun list(agentId: String, folder: MailboxFolder, beforeSeq: Long? = null, limit: Int? = null): List<MailItem> {
        require(limit == null || limit in 1..100) { "limit must be between 1 and 100" }
        val result = call(MailboxRpc.LIST) {
            put("agentId", agentId)
            put("folder", folder.wire)
            beforeSeq?.let { put("beforeSeq", it) }
            limit?.let { put("limit", it) }
        }.jsonObject["items"] as? JsonArray ?: return emptyList()
        return json.decodeFromJsonElement(ListSerializer(MailItem.serializer()), result)
    }

    suspend fun read(agentId: String, msgId: String, fromAgentId: String): MailItem =
        json.decodeFromJsonElement(MailItem.serializer(), call(MailboxRpc.READ) {
            put("agentId", agentId)
            put("msgId", msgId)
            put("fromAgentId", fromAgentId)
        })

    suspend fun claim(agentId: String, msgId: String, fromAgentId: String, handlingConversationId: String): Boolean =
        call(MailboxRpc.CLAIM) {
            put("agentId", agentId)
            put("msgId", msgId)
            put("fromAgentId", fromAgentId)
            put("handlingConversationId", handlingConversationId)
        }.jsonObject["claimed"]?.toString() == "true"

    private suspend fun call(method: String, params: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        rpc.invoke(method, buildJsonObject(params)) ?: error("$method returned no result")
}

enum class MailboxFolder(val wire: String) { INBOX("inbox"), SENT("sent"), AWAITING("awaiting") }

object MailboxRpc {
    const val LIST = "mailbox.list"
    const val READ = "mailbox.read"
    const val CLAIM = "mailbox.claim"
}
