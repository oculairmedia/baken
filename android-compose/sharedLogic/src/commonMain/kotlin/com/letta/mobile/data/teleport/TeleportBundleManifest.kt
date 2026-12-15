package com.letta.mobile.data.teleport

import com.letta.mobile.data.hash.Sha256
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** The B-4 manifest in the handoff. The continuation travels alongside this document, never inside it. */
@Serializable
internal data class TeleportBundleManifest(
    @SerialName("teleport_id") val teleportId: String,
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String,
    val memfs: TeleportMemoryTree,
    val conversations: List<TeleportConversation>,
    @SerialName("related_agents") val relatedAgents: List<TeleportRelatedAgent>,
    val closure: TeleportClosure,
    @SerialName("pending_approval_tool_call_ids") val pendingApprovalToolCallIds: List<String>,
) {
    val key: TeleportKey get() = TeleportKey(agentId, conversationId, teleportId)

    fun encode(): String = LettaJson.persisted.encodeToString(serializer(), this)

    companion object {
        fun decode(text: String): TeleportBundleManifest? = try {
            LettaJson.persisted.decodeFromString(serializer(), text)
        } catch (_: SerializationException) {
            null
        }
    }
}

@Serializable
internal data class TeleportClosure(@SerialName("max_depth") val maxDepth: Int, val truncated: Boolean)

@Serializable
internal data class TeleportMemoryTree(val head: String, val files: List<TeleportMemoryFile>) {
    fun valid(): Boolean {
        if (!GIT_OID.matches(head)) return false
        if (files.mapTo(mutableSetOf()) { it.path }.size != files.size) return false
        return files.all { it.valid() }
    }

    fun canonical(): TeleportMemoryTree = copy(files = files.sortedBy { it.path })
}

@Serializable
internal data class TeleportMemoryFile(val path: String, val sha256: String) {
    fun valid(): Boolean = validMemoryPath() && SHA256.matches(sha256)

    private fun validMemoryPath(): Boolean {
        val parts = path.split('/')
        if (parts.size < 2 || parts.first() !in MEMORY_ROOTS) return false
        return parts.all(::validSegment)
    }

    private fun validSegment(segment: String): Boolean {
        if (segment.isBlank() || segment in RELATIVE_SEGMENTS) return false
        return segment.none { it in RESERVED_PATH_CHARS || it.isISOControl() }
    }

    companion object {
        /** Hash the unmodified git blob bytes at the pinned HEAD, without its git object header. */
        @OptIn(ExperimentalStdlibApi::class)
        fun fromBlob(path: String, bytes: ByteArray): TeleportMemoryFile =
            TeleportMemoryFile(path, Sha256.digest(bytes).toHexString())
    }
}

@Serializable
internal data class TeleportConversation(
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("parent_conversation_id") val parentConversationId: String?,
    val depth: Int,
    @SerialName("message_count") val messageCount: Long,
    @SerialName("last_message_id") val lastMessageId: String?,
    val sha256: String,
)

@Serializable
internal enum class TeleportRelation {
    @SerialName("subagent") SUBAGENT,
    @SerialName("linked") LINKED,
}

@Serializable
internal data class TeleportRelatedAgent(
    @SerialName("agent_id") val agentId: String,
    val relation: TeleportRelation,
    @SerialName("log_seq") val logSeq: ULong,
    val memfs: TeleportMemoryTree,
)

/** SHA-256 comes from the owning checkpoint's messages.jsonl bytes, including line endings. */
internal data class TeleportTranscript(val sha256: String, val messageCount: Long, val lastMessageId: String?) {
    fun valid(): Boolean = SHA256.matches(sha256)
}

/** Read-only projection of one related log at a single canonical sequence. No placement mutation is exposed. */
internal data class TeleportReplica(
    val agentId: String,
    val logSeq: ULong,
    val memfs: TeleportMemoryTree,
    val transcripts: Map<String, TeleportTranscript>,
)

/** Independent checkpoint evidence. The linked agents and pending approvals belong only to the selected conversation. */
internal data class TeleportCheckpoint(
    val key: TeleportKey,
    val tree: TeleportSessionTree,
    val memfs: TeleportMemoryTree,
    val transcript: TeleportTranscript,
    val linkedAgentIds: Set<String>,
    val pendingApprovalToolCallIds: List<String>,
)

private val MEMORY_ROOTS = setOf("system", "reference")
private val RELATIVE_SEGMENTS = setOf(".", "..")
private val RESERVED_PATH_CHARS = setOf('\\', ':')
private val SHA256 = Regex("[0-9a-f]{64}")
private val GIT_OID = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
