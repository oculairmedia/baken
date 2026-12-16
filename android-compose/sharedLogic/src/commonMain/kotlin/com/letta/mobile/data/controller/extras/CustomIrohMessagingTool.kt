package com.letta.mobile.data.controller.extras

import com.letta.mobile.data.controller.capability.Capability
import com.letta.mobile.data.controller.extras.messaging.IrohMessageOptions
import com.letta.mobile.data.mailbox.MailItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One agent-facing mailbox surface. Discovery remains a separate tool. */
class CustomIrohMessagingTool(
    private val binary: String,
    private val identityDir: String? = null,
    private val addressStore: String? = null,
    private val runner: IrohCliRunner? = null,
    private val mailbox: AuthorizedMailboxPort? = null,
) : ExternalTool {
    override val name: String = TOOL_NAME
    override val description: String =
        "Agent mailbox: send, list, read, reply, or claim durable Iroh messages. " +
            "Mailbox access is authorized per calling agent. Use matrix_agent_message for human recipients."
    override val capability: Capability = Capability.AgentMessaging

    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("operation", schema("string", "One of send, list, read, reply, claim."))
            put("to", schema("string", "Recipient agent ID for send or reply."))
            put("body", schema("string", "Exact public message body for send or reply."))
            put("msg_id", schema("string", "Idempotency ID for send, or target message ID for read, reply, and claim."))
            put("from_agent_id", schema("string", "Original sender ID for read, reply, and claim."))
            put("folder", schema("string", "Mailbox folder: inbox, sent, or awaiting."))
            put("before_seq", schema("integer", "Return records before this sequence."))
            put("limit", schema("integer", "List limit from 1 through 100."))
            put("handling_conversation_id", schema("string", "Explicit authorized handling conversation for claim."))
            put("lane", schema("string", "Explicit destination lane for send."))
            put("conversation_id", schema("string", "Explicit destination conversation for send."))
            put("correlation", schema("object", "Task correlation as a string-to-string map."))
            put("reply_msg_id", schema("string", "Idempotency ID for a reply."))
        })
        put("required", buildJsonArray { add("operation") })
    }

    override suspend fun invoke(input: JsonObject, agentId: String?): ExternalToolResult {
        val caller = agentId ?: return error("cannot determine calling agentId")
        return dispatch(caller, input)
    }

    private suspend fun dispatch(caller: String, input: JsonObject): ExternalToolResult = when (string(input, "operation")) {
        "send" -> send(caller, input)
        "list" -> list(caller, input)
        "read" -> read(caller, input)
        "reply" -> reply(caller, input)
        "claim" -> claim(caller, input)
        else -> error("'operation' must be one of send, list, read, reply, claim")
    }

    private suspend fun send(caller: String, input: JsonObject): ExternalToolResult =
        parseSendRequest(caller, input).fold(
            onFailure = { error(it.message ?: "invalid send request") },
            onSuccess = { request -> runSend(caller, request) },
        )

    private suspend fun runSend(caller: String, request: SendRequest): ExternalToolResult {
        val effectiveRunner = runner ?: return error("no IrohCliRunner available on this platform")
        val result = effectiveRunner.send(
            binary,
            caller,
            request.to,
            request.body,
            IrohCliPaths(identityDir, addressStore, request.options),
        )
        return sendResult(request.to, result)
    }

    private fun sendResult(to: String, result: IrohCliSendResult): ExternalToolResult = when (result) {
        is IrohCliSendResult.Delivered -> success(buildJsonObject {
            put("ok", true)
            put("delivered", true)
            put("msgId", result.msgId)
            put("to", to)
        })
        is IrohCliSendResult.Accepted -> success(buildJsonObject {
            put("ok", true)
            put("accepted", true)
            put("delivered", false)
            put("msgId", result.msgId)
            put("to", result.toAgentId)
            result.reason?.let { put("reason", it) }
        })
        is IrohCliSendResult.Unaddressable -> error("target '$to' is unaddressable: ${result.reason}")
        is IrohCliSendResult.Failed -> error("send to '$to' failed: ${result.reason}")
    }

    private suspend fun list(caller: String, input: JsonObject): ExternalToolResult {
        val port = mailbox ?: return unavailable()
        return parseListRequest(input).fold(
            onFailure = { error(it.message ?: "invalid list request") },
            onSuccess = { request ->
                val items = port.list(caller, request.folder, request.beforeSeq, request.limit)
                success(buildJsonObject { put("items", Json.parseToJsonElement(Json.encodeToString(items))) })
            },
        )
    }

    private suspend fun read(caller: String, input: JsonObject): ExternalToolResult {
        val port = mailbox ?: return unavailable()
        return parseMessageReference(input).fold(
            onFailure = { error(it.message ?: "invalid message reference") },
            onSuccess = onSuccess@{ message ->
                val mailboxItem = port.read(caller, message.msgId, message.fromAgentId)
                    ?: return@onSuccess error("mailbox item not found or not authorized")
                item(mailboxItem)
            },
        )
    }

    private suspend fun reply(caller: String, input: JsonObject): ExternalToolResult {
        val port = mailbox ?: return unavailable()
        return parseReplyRequest(input).fold(
            onFailure = { error(it.message ?: "invalid reply request") },
            onSuccess = onSuccess@{ request ->
                val original = port.read(caller, request.message.msgId, request.message.fromAgentId)
                    ?: return@onSuccess error("mailbox item not found or not authorized")
                if (original.toAgentId != caller) return@onSuccess error("only the recipient can reply")
                runSend(caller, request.toSendRequest(original))
            },
        )
    }

    private suspend fun claim(caller: String, input: JsonObject): ExternalToolResult {
        val port = mailbox ?: return unavailable()
        return parseClaimRequest(input).fold(
            onFailure = { error(it.message ?: "invalid claim request") },
            onSuccess = { request ->
                if (port.claim(caller, request.message.msgId, request.message.fromAgentId, request.handlingConversationId)) {
                    success(buildJsonObject {
                        put("ok", true)
                        put("claimed", true)
                    })
                } else {
                    error("mailbox item could not be claimed")
                }
            },
        )
    }

    private fun item(item: MailItem): ExternalToolResult = success(
        Json.parseToJsonElement(Json.encodeToString(item)) as JsonObject,
    )

    private fun unavailable(): ExternalToolResult = error("mailbox capability is unavailable on this host")
    private fun error(reason: String): ExternalToolResult = ExternalToolResult.Error("agent_mailbox: $reason")
    private fun success(value: JsonObject): ExternalToolResult = ExternalToolResult.Success(value.toString())

    internal data class SendRequest(
        val to: String,
        val body: String,
        val options: IrohMessageOptions,
    )

    internal data class ListRequest(
        val folder: String,
        val beforeSeq: Long?,
        val limit: Int,
    )

    internal data class MessageReference(
        val msgId: String,
        val fromAgentId: String,
    )

    internal data class ReplyRequest(
        val message: MessageReference,
        val body: String,
        val replyMsgId: String?,
    ) {
        fun toSendRequest(original: MailItem): SendRequest = SendRequest(
            to = original.fromAgentId,
            body = body,
            options = IrohMessageOptions(
                conversationId = original.originConversationId,
                msgId = replyMsgId ?: "reply-${message.msgId}",
                replyTo = original.msgId,
                threadId = original.threadId,
            ),
        )
    }

    internal data class ClaimRequest(
        val message: MessageReference,
        val handlingConversationId: String,
    )

    companion object {
        const val TOOL_NAME: String = "agent_mailbox"
        private fun schema(type: String, description: String) = buildJsonObject {
            put("type", type)
            put("description", description)
        }
    }
}

private fun parseSendRequest(caller: String, input: JsonObject): Result<CustomIrohMessagingTool.SendRequest> = runCatching {
    val to = requiredString(input, "to")
    require(to != caller) { "refusing to send to self (from == to: $caller)" }
    CustomIrohMessagingTool.SendRequest(to, requiredString(input, "body"), parseMessageOptions(input))
}

private fun parseListRequest(input: JsonObject): Result<CustomIrohMessagingTool.ListRequest> = runCatching {
    val folder = string(input, "folder") ?: "inbox"
    require(folder in setOf("inbox", "sent", "awaiting")) { "'folder' must be inbox, sent, or awaiting" }
    val limit = int(input, "limit") ?: 100
    require(limit in 1..100) { "'limit' must be between 1 and 100" }
    CustomIrohMessagingTool.ListRequest(folder, long(input, "before_seq"), limit)
}

private fun parseMessageReference(input: JsonObject): Result<CustomIrohMessagingTool.MessageReference> = runCatching {
    CustomIrohMessagingTool.MessageReference(
        msgId = requiredString(input, "msg_id"),
        fromAgentId = requiredString(input, "from_agent_id"),
    )
}

private fun parseReplyRequest(input: JsonObject): Result<CustomIrohMessagingTool.ReplyRequest> = runCatching {
    CustomIrohMessagingTool.ReplyRequest(
        message = parseMessageReference(input).getOrThrow(),
        body = requiredString(input, "body"),
        replyMsgId = string(input, "reply_msg_id")?.also { require(it.isNotBlank()) { "'reply_msg_id' must be a non-empty string" } },
    )
}

private fun parseClaimRequest(input: JsonObject): Result<CustomIrohMessagingTool.ClaimRequest> = runCatching {
    CustomIrohMessagingTool.ClaimRequest(
        message = parseMessageReference(input).getOrThrow(),
        handlingConversationId = requiredString(input, "handling_conversation_id"),
    )
}

private fun requiredString(input: JsonObject, name: String): String {
    val value = string(input, name) ?: error("missing required input field '$name'")
    require(value.isNotBlank()) { "'$name' must not be blank" }
    return value
}

private fun string(input: JsonObject, name: String): String? = input[name]?.jsonPrimitive?.contentOrNull
private fun long(input: JsonObject, name: String): Long? = input[name]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
private fun int(input: JsonObject, name: String): Int? = input[name]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

private fun parseMessageOptions(input: JsonObject): IrohMessageOptions {
    fun optionalString(name: String): String? = input[name]?.let { element ->
        require(element is JsonPrimitive && element.isString && element.content.isNotBlank()) {
            "'$name' must be a non-empty string"
        }
        element.content
    }
    val conversationId = optionalString("conversation_id")
    val lane = optionalString("lane")
    val correlation = input["correlation"]?.let { element ->
        require(element is JsonObject) { "'correlation' must be an object of strings" }
        element.mapValues { (_, value) ->
            require(value is JsonPrimitive && value.isString) { "'correlation' requires string values" }
            value.content
        }
    }
    return IrohMessageOptions(conversationId, if (conversationId == null) lane else null, correlation, optionalString("msg_id"))
}
