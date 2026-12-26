package ca.oculair.baken.data.mailbox.client

import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.mailbox.MailItem
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Shared client for the host's `mailbox.list/read/claim` RPCs. */
class AdminRpcMailboxClient(
    private val rpc: AdminRpcInvoker,
    private val json: Json = ca.oculair.baken.data.serialization.LettaJson.adminRpc,
) {
    suspend fun list(agentId: AgentId, folder: MailboxFolder, beforeSeq: Long? = null, limit: Int? = null): List<MailItem> {
        require(limit == null || limit in 1..100) { "limit must be between 1 and 100" }
        val result = call(MailboxRpc.LIST) {
            put("agentId", agentId.value)
            put("folder", folder.wire)
            beforeSeq?.let { put("beforeSeq", it) }
            limit?.let { put("limit", it) }
        }.jsonObject["items"] as? JsonArray ?: return emptyList()
        return json.decodeFromJsonElement(ListSerializer(MailItem.serializer()), result)
    }

    suspend fun read(agentId: AgentId, msgId: MessageId, fromAgentId: AgentId): MailItem =
        json.decodeFromJsonElement(MailItem.serializer(), call(MailboxRpc.READ) {
            put("agentId", agentId.value)
            put("msgId", msgId.value)
            put("fromAgentId", fromAgentId.value)
        })

    suspend fun claim(agentId: AgentId, msgId: MessageId, fromAgentId: AgentId, handlingConversationId: ConversationId): Boolean =
        call(MailboxRpc.CLAIM) {
            put("agentId", agentId.value)
            put("msgId", msgId.value)
            put("fromAgentId", fromAgentId.value)
            put("handlingConversationId", handlingConversationId.value)
        }.jsonObject["claimed"]?.toString() == "true"

    private suspend fun call(method: String, params: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        rpc.invoke(method, buildJsonObject(params)) ?: error("$method returned no result")
}

enum class MailboxFolder(val wire: String) { INBOX("inbox"), SENT("sent"), AWAITING("awaiting") }

private object MailboxRpc {
    const val LIST = "mailbox.list"
    const val READ = "mailbox.read"
    const val CLAIM = "mailbox.claim"
}
