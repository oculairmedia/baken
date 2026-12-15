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
        val children = conversations.values.filter { it.kind == "subagent" }.groupBy { it.parentId }
        val dispatches = subagentLinks.entries.groupBy({ it.value }, { it.key })
        val selected = mutableListOf(TeleportNode(root, 0))
        val seen = mutableSetOf(root.id)
        var truncated = false
        var cursor = 0
        while (cursor < selected.size) {
            val (parent, depth) = selected[cursor++]
            // Tombstones account for retained dispatch links, but never enter the live closure.
            val records = children[parent.id].orEmpty()
            if (!records.map { it.agentId }.containsAll(dispatches[parent.id].orEmpty())) return null
            val direct = records.filter { it.deletedAtMs == null }.sortedBy { it.id }
            if (depth == TELEPORT_MAX_DEPTH) {
                truncated = truncated || direct.isNotEmpty()
                continue
            }
            if (!appendChildren(direct, depth + 1, seen, selected)) return null
        }
        return TeleportSelection(selected, truncated)
    }

    private fun appendChildren(
        children: List<TeleportSession>,
        depth: Int,
        seen: MutableSet<String>,
        selected: MutableList<TeleportNode>,
    ): Boolean {
        for (child in children) {
            if (!child.eligible(agentId) || !seen.add(child.id)) return false
            selected.add(TeleportNode(child, depth))
        }
        return true
    }

    private fun covers(key: TeleportKey, root: TeleportSession): Boolean {
        if (status != "agent" || header["schema"] != JsonPrimitive("baken.catalog.agent/1")) return false
        if (agentId != key.agentId || !root.isLiveRootFor(agentId)) return false
        if (conversations.any { (id, node) -> id != node.id }) return false
        return violations.none { violation ->
            val path = violation["path"] as? JsonPrimitive
            path == null || path.content.removePrefix("/").substringBefore('/') in TREE_FIELDS
        }
    }

    companion object {
        private val TREE_FIELDS = setOf("conversations", "subagentLinks", "deleted")

        fun fromCatalog(key: TeleportKey, json: String): TeleportSessionTree? = try {
            LettaJson.persisted.decodeFromString(serializer(), json).takeIf {
                it.status == "agent" && it.agentId == key.agentId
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
    fun isLiveRootFor(owner: String): Boolean =
        agentId == owner && deletedAtMs == null && !orphan && id.isNotBlank()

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
