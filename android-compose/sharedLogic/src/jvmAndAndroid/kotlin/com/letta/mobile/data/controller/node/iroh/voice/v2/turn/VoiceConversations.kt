package com.letta.mobile.data.controller.node.iroh.voice.v2.turn

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Where a voice turn for an agent goes. The turn lands in the conversation the person is already in with that agent
 * when the client names it as focused (and it really is that agent's); otherwise in one dedicated voice conversation
 * per agent, found by its tag or created once. The conversation is the host's, never a device's: two devices
 * speaking to one agent share it.
 */
internal interface VoiceConversations {
    /**
     * The conversation a turn for [agent] belongs in: [focused] when it exists and is [agent]'s, else the agent's
     * dedicated voice conversation. Throws [VoiceV2Refusal] (`voice.upstream_unreachable` when the App Server cannot
     * be asked, `voice.upstream_rejected` when it refuses to create one).
     */
    suspend fun conversationFor(agent: AgentId, focused: ConversationId?): ConversationId
}

/**
 * [VoiceConversations] over the App Server's conversation commands, the same ones `conversation.create` and the inbox
 * lane use; no parallel store. The dedicated conversation carries the tag [DEDICATED_TAG], which is not a `lane:` tag,
 * so it stays an ordinary, targetable conversation in every client.
 */
internal class AppServerVoiceConversations(
    private val client: AppServerClient,
    private val requestId: () -> String = { "voice-${UUID.randomUUID()}" },
    /** The agents' memory, where each one's persona and identity blocks are read ([PersonaMemory]); null reads none. */
    private val memory: AgentMemoryBlocks? = null,
) : VoiceConversations {
    private val lock = Mutex()
    private val known = ConcurrentHashMap<AgentId, ConversationId>()

    override suspend fun conversationFor(agent: AgentId, focused: ConversationId?): ConversationId {
        if (focused != null && ownedBy(focused, agent)) return focused
        known[agent]?.let { return it }
        return lock.withLock { known[agent] ?: (find(agent) ?: create(agent)).also { known[agent] = it } }
    }

    suspend fun contextRows(agent: AgentId, conversation: ConversationId, mayRead: () -> Boolean): JsonArray? {
        if (!mayRead()) return null
        if (!ownedBy(conversation, agent)) return null
        if (!mayRead()) return null
        val query = buildJsonObject {
            put("agent_id", agent.value)
            put("limit", LIVE_CONTEXT_ROWS)
            put("order", "desc")
        }
        val response = client.conversationMessagesList(
            AppServerCommand.ConversationMessagesList(requestId(), conversation.value, query),
        )
        return response.messages?.takeIf { response.success && it.size <= LIVE_CONTEXT_ROWS }
    }

    /**
     * Who the voice speaks as (the agent's name, its one-line description, its own persona block and its short identity block
     * from memory, read once) and the
     * conversation's own title. A missing field is simply absent; an App Server or memory that cannot answer yields nothing
     * rather than an error.
     */
    suspend fun liveMeta(agent: AgentId, conversation: ConversationId, mayRead: () -> Boolean): LiveMeta {
        if (!mayRead()) return LiveMeta()
        val found = optional { client.agentRetrieve(AppServerCommand.AgentRetrieve(requestId(), agent.value)) }
            ?.takeIf { it.success }?.agent
        if (!mayRead()) return LiveMeta()
        val name = found?.stringField("name")
        val blocks = memory?.let { optional { it.blocksOf(agent) } }.orEmpty()
        val identity = optional { PersonaMemory.identityOf(blocks, name) }
        val identityBlock = optional { PersonaMemory.identityBlockOf(blocks) }
        if (!mayRead()) return LiveMeta()
        val chat = optional {
            client.conversationRetrieve(AppServerCommand.ConversationRetrieve(requestId(), conversation.value))
        }?.takeIf { it.success }?.conversation?.takeIf { it.stringField("agent_id") == agent.value }
        return LiveMeta.of(name, found?.stringField("description"), chat?.stringField("summary"), identity, identityBlock)
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (expectedFailure: Exception) {
        null
    }

    private suspend fun ownedBy(conversation: ConversationId, agent: AgentId): Boolean {
        val response = call { client.conversationRetrieve(AppServerCommand.ConversationRetrieve(requestId(), conversation.value)) }
        return response.success && response.conversation?.stringField("agent_id") == agent.value
    }

    private suspend fun find(agent: AgentId): ConversationId? {
        val query = buildJsonObject {
            put("agent_id", agent.value)
            put("limit", LIST_LIMIT)
            put("include_hidden", true)
        }
        val response = call { client.conversationList(AppServerCommand.ConversationList(requestId(), query)) }
        if (!response.success) throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_REJECTED)
        val rows = response.conversations ?: return null
        return rows.asSequence().mapNotNull { it as? JsonObject }
            .firstOrNull { row -> row.isDedicatedOf(agent) }
            ?.stringField("id")?.let(::ConversationId)
    }

    private suspend fun create(agent: AgentId): ConversationId {
        val body = buildJsonObject {
            put("agent_id", agent.value)
            put("summary", DEDICATED_SUMMARY)
            put("tags", JsonArray(listOf(JsonPrimitive(DEDICATED_TAG))))
        }
        val response = call { client.conversationCreate(AppServerCommand.ConversationCreate(requestId(), body)) }
        val id = response.conversation?.stringField("id")
        if (!response.success || id == null) throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_REJECTED)
        return ConversationId(id)
    }

    /** Runs an App Server call; a transport failure (no connection, unsupported client) is an unreachable upstream. */
    private suspend fun <T> call(block: suspend () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (expectedFailure: Exception) {
        throw VoiceV2Refusal(HostVoiceErrorCode.UPSTREAM_UNREACHABLE)
    }

    private fun JsonObject.stringField(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.hasTag(tag: String): Boolean =
        (this["tags"] as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull == tag } == true

    /** Whether this conversation row is [agent]'s dedicated voice conversation, still in use. */
    private fun JsonObject.isDedicatedOf(agent: AgentId): Boolean =
        stringField("agent_id") == agent.value && hasTag(DEDICATED_TAG) && this["archived"] != JsonPrimitive(true)

    internal companion object {
        /** The tag of an agent's dedicated voice conversation; deliberately not a `lane:` tag. */
        const val DEDICATED_TAG: String = "voice:dedicated"
        private const val DEDICATED_SUMMARY = "Voice"
        private const val LIST_LIMIT = 500
    }
}

/** Voice conversations in memory: tests. One dedicated conversation per agent, and any focused conversation is trusted. */
internal class InMemoryVoiceConversations(private val owners: Map<ConversationId, AgentId> = emptyMap()) : VoiceConversations {
    private val dedicated = ConcurrentHashMap<AgentId, ConversationId>()

    override suspend fun conversationFor(agent: AgentId, focused: ConversationId?): ConversationId {
        if (focused != null && owners[focused] == agent) return focused
        return dedicated.getOrPut(agent) { ConversationId("voice-${agent.value}") }
    }
}
