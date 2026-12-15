package com.letta.mobile.data.node

import com.letta.mobile.data.feed.client.FeedLink
import com.letta.mobile.data.feed.client.FeedReply
import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.feed.wire.FeedCursor
import com.letta.mobile.data.model.HostId
import com.letta.mobile.data.model.resolveConversationReadTarget
import com.letta.mobile.data.node.attach.NodeSessionAppServerTransport
import com.letta.mobile.data.transport.iroh.pairedPlacement
import com.letta.mobile.data.transport.iroh.pairedRead
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/** One verified peer, agent and conversation. No client, credentials, input or general RPC access escapes. */
internal class PairedSiblingLease(
    selection: PairedSiblingSelection,
    capabilities: Set<String>,
    transport: NodeSessionAppServerTransport,
    revoke: () -> Unit,
    current: () -> Boolean,
) : FeedLink {
    private class Access(
        val transport: NodeSessionAppServerTransport,
        val revoke: () -> Unit,
        val current: () -> Boolean,
    )

    val endpoint: HostId = selection.target
    private val agent = selection.agent
    private val conversation = selection.conversation
    private val journal = resolveConversationReadTarget(conversation)?.first ?: conversation
    private val access = AtomicReference<Access?>(Access(transport, revoke, current))
    private val id = MutableStateFlow<String?>(UUID.randomUUID().toString())

    override val connection = id.asStateFlow()
    override val hostCapabilities: Set<String> = capabilities.toSet()
        get() = if (isCurrent()) field else emptySet()

    override val pushes: Flow<JsonObject> = flow {
        val stream = active()?.transport?.streamFrames ?: return@flow
        stream.collect { received ->
            val frame = received.raw
            if (isCurrent() && frame["type"] == JsonPrimitive(ConversationFeedWire.FRAME_TYPE) &&
                frame[ConversationFeedWire.AGENT_ID] == JsonPrimitive(agent.value) &&
                frame[ConversationFeedWire.CONVERSATION] == JsonPrimitive(journal.value)
            ) {
                emit(frame)
            }
        }
    }

    fun isCurrent(): Boolean = active() != null

    /** Only validated results from two independent, still live sessions can enable this lease. */
    internal suspend fun agreesWith(confirms: (JsonObject) -> Boolean): Boolean {
        val captured = active() ?: return false
        val result = pairedPlacement(agent.value, captured.transport::adminRpc) ?: return false
        return active() === captured && confirms(result) && active() === captured
    }

    override suspend fun call(method: String, params: JsonObject): FeedReply {
        if (method != ConversationFeedWire.SUBSCRIBE || !matches(params)) return FeedReply(false)
        val captured = active() ?: return FeedReply(false)
        val page = pairedRead { captured.transport.adminRpc(ConversationFeedWire.SUBSCRIBE, "", params.toString()) }
        if (page != null && active() === captured) return FeedReply(true, page)
        captured.revoke()
        return FeedReply(false)
    }

    private fun matches(params: JsonObject): Boolean {
        val from = params[ConversationFeedWire.FROM]
        if (from != null && !validCursor(from)) return false
        return params == buildJsonObject {
            put(ConversationFeedWire.AGENT_ID, agent.value)
            put(ConversationFeedWire.CONVERSATION_ID, conversation.value)
            from?.let { put(ConversationFeedWire.FROM, it) }
        }
    }

    private fun active(): Access? = access.get()?.takeIf { it.current() }

    internal fun retire() {
        access.set(null)
        id.value = null
    }
}

private fun validCursor(raw: kotlinx.serialization.json.JsonElement): Boolean = try {
    val cursor = Json.decodeFromJsonElement<FeedCursor>(raw)
    cursor.epoch >= 0 && cursor.seq >= 0 && Json.encodeToJsonElement(cursor) == raw
} catch (_: IllegalArgumentException) {
    false
}
