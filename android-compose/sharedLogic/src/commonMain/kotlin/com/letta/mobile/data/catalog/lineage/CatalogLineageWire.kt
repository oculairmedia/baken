package com.letta.mobile.data.catalog.lineage

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Names of the session-tree lineage routes (catalog-v1 §6.4), shared by host and client. The agent's
 * holder records each fork, edit, rerun and aside a person makes in the agent's catalog session
 * tree; every device reads its parents from there. No client keeps a lineage of its own.
 */
object CatalogLineageWire {
    /** Advertised by a host that serves both routes. */
    const val CAPABILITY: String = "catalog_lineage_v1"

    /** Records one client branch. */
    const val RECORD: String = "catalog.lineage.record"

    /** Reads one agent's branches. */
    const val GET: String = "catalog.lineage.get"

    /** Both routes. */
    val METHODS: Set<String> = setOf(RECORD, GET)

    /** No core node runs on the host, so it holds no catalog. */
    const val CORE_OFF: String = "core_off"

    /** The request was malformed. */
    const val INVALID_PARAMS: String = "invalid_params"

    /** The host's node does not hold the agent, so it cannot write its tree. */
    const val NOT_HOLDER: String = "not_holder"

    /** The catalog refused the branch: a kind clients may not record, or a conversation recorded differently. */
    const val INVALID_BRANCH: String = "invalid_branch"
}

/** A session-tree node's kind (catalog-v1 §3.4); [Unknown] for a value from a later minor. */
enum class LineageKind(val wire: String) {
    Root("root"),
    Fork("fork"),
    Edit("edit"),
    Rerun("rerun"),
    Aside("aside"),
    Subagent("subagent"),
    Divergence("divergence"),
    Unknown("unknown"),
    ;

    /** A branch a person makes from a conversation, which a client asks the holder to record. */
    val isClientBranch: Boolean get() = this == Fork || this == Edit || this == Rerun || this == Aside

    companion object {
        fun fromWire(value: String?): LineageKind = entries.firstOrNull { it.wire == value } ?: Unknown
    }
}

/** `catalog.lineage.record` params: a branch [conversationId] made from [parentId] of [agentId]. */
@Serializable
data class LineageRecordParams(
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("parent_id") val parentId: String,
    val kind: String,
    /** The fork's last shared message, the edited or re-sent prompt, or the aside's anchor. */
    @SerialName("message_id") val messageId: String? = null,
) {
    /** Whether the agent, both conversations and the kind are present; the catalog checks the rest. */
    val wellFormed: Boolean
        get() = listOf(agentId, conversationId, parentId, kind).none(String::isBlank)

    /** The core's `BranchRequest` (catalog-v1 §6.4) these params ask for, as JSON. */
    fun coreRequest(): JsonObject = buildJsonObject {
        put("agentId", agentId)
        put("conversationId", conversationId)
        put("parentId", parentId)
        put("kind", kind)
        put("messageId", messageId?.takeIf(String::isNotBlank)?.let(::JsonPrimitive) ?: JsonNull)
    }
}

/** `catalog.lineage.record` result: false when the tree already held that exact branch. */
@Serializable
data class LineageRecordResult(val recorded: Boolean)

/** `catalog.lineage.get` params: the agent whose tree to read. */
@Serializable
data class LineageTreeParams(@SerialName("agent_id") val agentId: String)

/** One branch of an agent's tree: [conversationId] came from [parentId] as [kind]. */
@Serializable
data class LineageEdge(
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("parent_id") val parentId: String,
    val kind: String,
)

/** `catalog.lineage.get` result: the agent's branches, or none while its tree has not reached the host. */
@Serializable
data class LineageTreeResult(
    @SerialName("agent_id") val agentId: String,
    /** False while the host's node has no copy of the agent's tree. */
    val available: Boolean,
    /** Empty while not [available]. */
    val branches: List<LineageEdge>,
)

/**
 * The branches of an agent view (catalog-v1 §3.4, the core's `catalog_session_tree_json`): every node
 * with a parent, by conversation id. Roots have none.
 */
fun lineageEdgesOfAgentView(viewJson: String): List<LineageEdge> {
    val conversations = Json.parseToJsonElement(viewJson).jsonObject["conversations"] as? JsonObject ?: return emptyList()
    return conversations.mapNotNull { (id, node) ->
        val fields = node as? JsonObject ?: return@mapNotNull null
        val parent = (fields["parentId"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        LineageEdge(id, parent, fields["kind"]?.jsonPrimitive?.contentOrNull ?: LineageKind.Unknown.wire)
    }.sortedBy(LineageEdge::conversationId)
}
