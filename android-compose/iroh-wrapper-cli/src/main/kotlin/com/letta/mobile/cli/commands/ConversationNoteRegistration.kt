package com.letta.mobile.cli.commands

import com.letta.mobile.data.controller.extras.ExternalToolRegistry
import com.letta.mobile.data.controller.extras.ToolSource
import com.letta.mobile.data.controller.node.iroh.LocalBackendAdminStore
import com.letta.mobile.data.controller.node.iroh.LocalBackendLayout
import com.letta.mobile.data.messaging.note.ConversationNoteTools
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.IdFormats
import com.letta.mobile.data.transport.appserver.AppServerClient
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** Bind the shared policy to the wrapper's existing client and read-only backend metadata. */
internal fun registerConversationNoteTools(registry: ExternalToolRegistry, client: AppServerClient, backend: File?) {
    if (backend == null) return
    val store = LocalBackendAdminStore(backend)
    val started = System.nanoTime()
    val notes = ConversationNoteTools(
        { client },
        { agent -> listConversationsForAgent(store, agent.value).map { it.conversation to it.busy } },
        { agent, target -> readConversation(backend, agent, target) },
        { (System.nanoTime() - started) / NANOS_PER_MILLI },
    )
    registry.addSource(ToolSource.static("conversation-note-v1", listOf(notes.send, notes.list)))
}

private suspend fun readConversation(backend: File, agent: AgentId, target: ConversationId): Conversation? =
    withContext(Dispatchers.IO) {
        val defaultOwner = target.value.takeIf(IdFormats::hasDefaultConversationPrefix)
            ?.removePrefix(IdFormats.DEFAULT_CONVERSATION_PREFIX)?.let(::AgentId)
        val storedTarget = if (defaultOwner == null) target else ConversationId(IdFormats.DEFAULT_CONVERSATION_ID)
        val file = File(
            LocalBackendLayout.conversationDir(backend, storedTarget, defaultOwner ?: agent),
            LocalBackendLayout.CONVERSATION_FILE,
        )
        if (!file.isFile || file.length() > MAX_METADATA_BYTES) return@withContext null
        val metadata = Json.parseToJsonElement(file.readText()).jsonObject
        if (metadata["agent_id"] == null) return@withContext null
        val conversation = decodeConversation(metadata, agent.value) ?: return@withContext null
        when (conversation.id) {
            target -> conversation
            storedTarget -> conversation.copy(id = target)
            else -> null
        }
    }

private const val MAX_METADATA_BYTES = 1_048_576L
private const val NANOS_PER_MILLI = 1_000_000L
