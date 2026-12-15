package com.letta.mobile.data.teleport

import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The membership-resolved agent document returned by the core's catalog view. */
@Serializable
internal data class TeleportSessionTree(
    val status: String,
    val header: JsonObject,
    val agentId: String,
    val conversations: Map<String, TeleportSession>,
    val subagentLinks: Map<String, String>,
    val violations: List<JsonObject>,
) {
    /** Only subagent dispatches descend. Forks, sibling chats, deleted nodes and explicit links never expand. */
    fun select(key: TeleportKey): TeleportSelection? {
        val root = conversations[key.conversationId]?.takeIf { covers(key, it) } ?: return null
        val children = conversations.values.filter { it.kind == "subagent" && it.deletedAtMs == null }
            .groupBy { it.parentId }
        val dispatches = subagentLinks.entries.groupBy({ it.value }, { it.key })
        val selected = mutableListOf(TeleportNode(root, 0))
        val seen = mutableSetOf(root.id)
        var truncated = false
        var cursor = 0
        while (cursor < selected.size) {
            val (parent, depth) = selected[cursor++]
            val direct = children[parent.id].orEmpty().sortedBy { it.id }
            if (!direct.map { it.agentId }.containsAll(dispatches[parent.id].orEmpty())) return null
            if (depth == TELEPORT_MAX_DEPTH) {
                truncated = truncated || direct.isNotEmpty()
            } else {
                for (child in direct) {
                    if (!child.eligible(agentId) || !seen.add(child.id)) return null
                    selected.add(TeleportNode(child, depth + 1))
                }
            }
        }
        return TeleportSelection(selected, truncated)
    }

    private fun covers(key: TeleportKey, root: TeleportSession): Boolean {
        if (status != "agent" || header["schema"] != JsonPrimitive("baken.catalog.agent/1")) return false
        val wrongOwner = agentId != key.agentId || root.agentId != agentId
        if (wrongOwner || root.deletedAtMs != null || root.orphan || root.id.isBlank()) return false
        if (conversations.any { (id, node) -> id != node.id }) return false
        return violations.none { violation ->
            val path = violation["path"] as? JsonPrimitive
            path == null || path.content.removePrefix("/").substringBefore('/') in TREE_FIELDS
        }
    }

    companion object {
        private val TREE_FIELDS = setOf("conversations", "subagentLinks", "deleted")

        fun fromCatalog(agentId: String, json: String): TeleportSessionTree? = try {
            LettaJson.persisted.decodeFromString(serializer(), json).takeIf {
                it.status == "agent" && it.agentId == agentId
            }
        } catch (_: SerializationException) {
            null
        }
    }
}

/** The resolved top-level status in core-catalog already applies the terminal-wins rule. */
@Serializable
internal data class TeleportSession(
    val id: String,
    val agentId: String,
    val parentId: String?,
    val kind: String,
    val status: String?,
    val orphan: Boolean,
    val deletedAtMs: Long?,
) {
    fun eligible(owner: String): Boolean {
        val scoped = !orphan && id.isNotBlank() && agentId.isNotBlank() && agentId != owner
        return scoped && status != null && status in setOf("running", "done", "failed", "cancelled")
    }
}

internal const val TELEPORT_MAX_DEPTH = 3

internal data class TeleportNode(val session: TeleportSession, val depth: Int)

internal data class TeleportSelection(val nodes: List<TeleportNode>, val truncated: Boolean) {
    val dispatched: Set<String> = nodes.drop(1).mapTo(linkedSetOf()) { it.session.agentId }
    val running: Set<TeleportRuntimeScope> = nodes.drop(1).mapNotNull { (session, _) ->
        if (session.status == "running") TeleportRuntimeScope(session.agentId, session.id) else null
    }.toSet()
}
