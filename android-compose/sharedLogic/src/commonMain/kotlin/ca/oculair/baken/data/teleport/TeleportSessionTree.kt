package ca.oculair.baken.data.teleport

import ca.oculair.baken.data.serialization.LettaJson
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
            val direct = liveChildren(children[parent.id].orEmpty(), dispatches[parent.id].orEmpty()) ?: return null
            if (depth == TELEPORT_MAX_DEPTH) {
                truncated = truncated || direct.isNotEmpty()
            } else if (!appendChildren(direct, depth + 1, seen, selected)) {
                return null
            }
        }
        return TeleportSelection(selected, truncated)
    }

    private fun liveChildren(records: List<TeleportSession>, dispatchedAgents: List<String>): List<TeleportSession>? {
        // Tombstones prove retained dispatches, but only live children enter the closure or mark it truncated.
        if (!records.map { it.agentId }.containsAll(dispatchedAgents)) return null
        return records.filter { it.deletedAtMs == null }.sortedBy { it.id }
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
        if (!belongsTo(key) || !root.isLiveRootFor(agentId)) return false
        if (header["schema"] != JsonPrimitive("baken.catalog.agent/1")) return false
        if (conversations.any { (id, node) -> id != node.id }) return false
        return violations.none(::affectsTree)
    }

    private fun belongsTo(key: TeleportKey): Boolean = status == "agent" && agentId == key.agentId

    private fun affectsTree(violation: JsonObject): Boolean {
        val path = violation["path"] as? JsonPrimitive ?: return true
        if (!path.isString) return true
        val field = path.content.removePrefix("/").substringBefore('/')
        return field.isBlank() || field in TREE_FIELDS
    }

    companion object {
        private val TREE_FIELDS = setOf("conversations", "subagentLinks", "deleted")

        fun fromCatalog(key: TeleportKey, json: String): TeleportSessionTree? = try {
            LettaJson.persisted.decodeFromString(serializer(), json).takeIf { it.belongsTo(key) }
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
    private fun live(): Boolean = deletedAtMs == null && !orphan && id.isNotBlank()

    fun isLiveRootFor(owner: String): Boolean = agentId == owner && live()

    fun eligible(owner: String): Boolean {
        if (!live()) return false
        if (agentId.isBlank() || agentId == owner) return false
        return when (status) {
            "running", "done", "failed", "cancelled" -> true
            else -> false
        }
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
