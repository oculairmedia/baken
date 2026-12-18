package com.letta.mobile.data.chat.branch

import com.letta.mobile.data.catalog.lineage.CatalogLineageWire
import com.letta.mobile.data.catalog.lineage.LineageEdge
import com.letta.mobile.data.catalog.lineage.LineageKind
import com.letta.mobile.data.catalog.lineage.LineageRecordParams
import com.letta.mobile.data.catalog.lineage.LineageRecordResult
import com.letta.mobile.data.catalog.lineage.LineageTreeParams
import com.letta.mobile.data.catalog.lineage.LineageTreeResult

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement

/**
 * A host that keeps one session tree per agent and answers the lineage routes as the holder does
 * (catalog-v1 §6.4): the same branch again changes nothing, a conversation already recorded under
 * another parent or kind is refused, and so is any kind a client may not record.
 */
internal class FakeLineageHost(override var supported: Boolean = true) : CatalogLineageLink {
    /** Every branch held, by agent then conversation. */
    val trees = mutableMapOf<String, MutableMap<String, LineageEdge>>()

    /** Every call, in order. */
    val calls = mutableListOf<Pair<String, JsonObject>>()

    /** When set, every call fails with this code. */
    var failing: String? = null

    override suspend fun call(method: String, params: JsonObject): JsonElement? {
        calls += method to params
        failing?.let { throw CatalogLineageException(it) }
        return when (method) {
            CatalogLineageWire.RECORD -> record(Json.decodeFromJsonElement(LineageRecordParams.serializer(), params))
            CatalogLineageWire.GET -> tree(Json.decodeFromJsonElement(LineageTreeParams.serializer(), params))
            else -> throw CatalogLineageException("Unknown method: $method")
        }
    }

    private fun record(params: LineageRecordParams): JsonElement {
        if (!LineageKind.fromWire(params.kind).isClientBranch) throw CatalogLineageException(CatalogLineageWire.INVALID_BRANCH)
        val tree = trees.getOrPut(params.agentId) { mutableMapOf() }
        val edge = LineageEdge(params.conversationId, params.parentId, params.kind)
        val held = tree[params.conversationId]
        if (held != null && held != edge) throw CatalogLineageException(CatalogLineageWire.INVALID_BRANCH)
        tree[params.conversationId] = edge
        return Json.encodeToJsonElement(LineageRecordResult(recorded = held == null))
    }

    private fun tree(params: LineageTreeParams): JsonElement {
        val tree = trees[params.agentId]
        val branches = tree?.values?.sortedBy { it.conversationId }.orEmpty()
        val result = LineageTreeResult(params.agentId, available = tree != null, branches = branches)
        return Json.encodeToJsonElement(result)
    }
}
