package ca.oculair.baken.data.catalog.lineage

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
import kotlinx.serialization.json.longOrNull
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
internal data class LineageRecordResult(val recorded: Boolean)

/** `catalog.lineage.get` params: the agent whose tree to read. */
@Serializable
data class LineageTreeParams(@SerialName("agent_id") val agentId: String)

/**
 * One branch of an agent's tree: [conversationId] came from [parentId] as [kind]. A `divergence` node
 * also carries its [divergence] provenance (absent from a host that predates it).
 */
@Serializable
internal data class LineageEdge(
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("parent_id") val parentId: String,
    val kind: String,
    val divergence: LineageDivergence? = null,
)

/**
 * Where a divergence-as-fork came from (catalog-v1 §3.4 `divergence` detail, log-v1 §8.2): the
 * stranded line was written on [strandedHolder] (named [strandedHolderName] when the host's membership
 * knows it) and is kept as [branchConversationId]; [detectedBy] recorded it at [detectedAtMs].
 */
@Serializable
data class LineageDivergence(
    /** `local-conv-<node id>`: the conversation holding the stranded line. */
    @SerialName("branch_conversation_id") val branchConversationId: String,
    /** The node, hex, whose line was stranded: the one that wrote this branch. */
    @SerialName("stranded_holder") val strandedHolder: String,
    @SerialName("stranded_holder_name") val strandedHolderName: String? = null,
    /** The node, hex, that recorded the divergence. */
    @SerialName("detected_by") val detectedBy: String,
    @SerialName("detected_at_ms") val detectedAtMs: Long,
)

/** The conversation a branch was made from, and how, as the agent's catalog session tree records it. */
data class ConversationParent(
    val conversationId: String,
    val kind: LineageKind,
    /** A divergence's provenance; null for every other kind. */
    val divergence: LineageDivergence? = null,
)

/** `catalog.lineage.get` result: the agent's branches, or none while its tree has not reached the host. */
@Serializable
internal data class LineageTreeResult(
    @SerialName("agent_id") val agentId: String,
    /** False while the host's node has no copy of the agent's tree. */
    val available: Boolean,
    /** Empty while not [available]. */
    val branches: List<LineageEdge>,
)

/**
 * The branches of an agent view (catalog-v1 §3.4, the core's `catalog_session_tree_json`): every node
 * with a parent, by conversation id. Roots have none. A divergence carries its provenance, the
 * stranded holder named from [nodeNames] (node id hex to display name) when it has one.
 */
internal fun lineageEdgesOfAgentView(viewJson: String, nodeNames: Map<String, String> = emptyMap()): List<LineageEdge> {
    val conversations = Json.parseToJsonElement(viewJson).jsonObject["conversations"] as? JsonObject ?: return emptyList()
    return conversations.mapNotNull { (id, node) ->
        val fields = node as? JsonObject ?: return@mapNotNull null
        val parent = (fields["parentId"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val kind = fields["kind"]?.jsonPrimitive?.contentOrNull ?: LineageKind.Unknown.wire
        val detail = (fields["detail"] as? JsonObject)?.takeIf { kind == LineageKind.Divergence.wire }
        val divergence = detail?.let { divergenceOf(id, it, nodeNames) }
        LineageEdge(id, parent, kind, divergence)
    }.sortedBy(LineageEdge::conversationId)
}

/** The provenance in a divergence node's [detail]; null when the detail lacks it. */
private fun divergenceOf(id: String, detail: JsonObject, nodeNames: Map<String, String>): LineageDivergence? {
    val stranded = detail.text("strandedHolder") ?: return null
    val detectedBy = detail.text("detectedBy") ?: return null
    val at = (detail["detectedAtMs"] as? JsonPrimitive)?.longOrNull ?: return null
    return LineageDivergence(DIVERGENCE_BRANCH_PREFIX + id, stranded, nodeNames[stranded], detectedBy, at)
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

/** log-v1 §8.2: a divergence's branch conversation is this prefix and the catalog node's id. */
private const val DIVERGENCE_BRANCH_PREFIX = "local-conv-"
