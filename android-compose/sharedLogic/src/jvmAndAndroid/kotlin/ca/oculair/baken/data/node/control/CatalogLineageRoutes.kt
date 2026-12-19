package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.data.catalog.lineage.CatalogLineageWire
import ca.oculair.baken.data.catalog.lineage.LineageRecordParams
import ca.oculair.baken.data.catalog.lineage.LineageRecordResult
import ca.oculair.baken.data.catalog.lineage.LineageTreeParams
import ca.oculair.baken.data.catalog.lineage.LineageTreeResult
import ca.oculair.baken.data.catalog.lineage.lineageEdgesOfAgentView
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * The host's session-tree lineage routes (catalog-v1 §6.4): `catalog.lineage.record` has this node,
 * as the agent's holder, record a fork, edit, rerun or aside in the agent's catalog session tree, and
 * `catalog.lineage.get` reads the agent's branches from this node's replica. The running core is
 * resolved afresh on every call. The router has already checked the capability, the named agent's
 * scope and the owner of `conversation_id`; for an agent-scoped peer both conversations must be the
 * named agent's own by the host's records.
 */
internal class CatalogLineageRoutes(private val current: () -> CoreNodeHandle?) {
    fun install(router: AdminRpcRouter) {
        router.registerScoped(CatalogLineageWire.RECORD) { params, context -> record(router, decode(params), context) }
        router.registerScoped(CatalogLineageWire.GET) { params, _ -> tree(decode<LineageTreeParams>(params)) }
        router.featureCapabilities += CatalogLineageWire.CAPABILITY
    }

    private suspend fun record(router: AdminRpcRouter, params: LineageRecordParams, context: AdminRpcRequestContext): JsonElement {
        if (!params.wellFormed) adminError(CatalogLineageWire.INVALID_PARAMS)
        if (context.authorizedAgentIds != null && !ownedBy(router, params)) adminError(CatalogLineageWire.INVALID_PARAMS)
        val recorded = onCore { node ->
            try {
                node.catalogRecordBranch(params.coreRequest().toString())
            } catch (_: CoreException.Refused) {
                adminError(CatalogLineageWire.NOT_HOLDER)
            } catch (_: CoreException.Catalog) {
                adminError(CatalogLineageWire.INVALID_BRANCH)
            } catch (_: CoreException.InvalidArgument) {
                adminError(CatalogLineageWire.INVALID_BRANCH)
            }
        }
        return Json.encodeToJsonElement(LineageRecordResult(recorded))
    }

    /** Both conversations belong to the named agent by the host's own records, looked up afresh (never a cached owner). */
    private suspend fun ownedBy(router: AdminRpcRouter, params: LineageRecordParams): Boolean =
        listOf(params.conversationId, params.parentId).all { router.currentOwnerOf(ConversationId(it)) == params.agentId }

    private suspend fun tree(params: LineageTreeParams): JsonElement {
        if (params.agentId.isBlank()) adminError(CatalogLineageWire.INVALID_PARAMS)
        val (view, names) = onCore { node ->
            try {
                node.catalogSessionTreeJson(AgentId(params.agentId)) to memberNames(node)
            } catch (_: CoreException.Catalog) {
                null to emptyMap()
            }
        }
        val result = view?.let { LineageTreeResult(params.agentId, available = true, branches = lineageEdgesOfAgentView(it, names)) }
            ?: LineageTreeResult(params.agentId, available = false, branches = emptyList())
        return Json.encodeToJsonElement(result)
    }

    /** Each named member's display name by node id, so a divergence names the node that wrote it; none when membership is unreadable. */
    private suspend fun memberNames(node: CoreNodeHandle): Map<String, String> = try {
        node.membership().members.mapNotNull { member -> member.name?.takeIf(String::isNotBlank)?.let { member.nodeId to it } }.toMap()
    } catch (_: CoreException) {
        emptyMap()
    }

    private suspend fun <T> onCore(operation: suspend (CoreNodeHandle) -> T): T {
        val node = current()?.takeIf { it.isRunning } ?: adminError(CatalogLineageWire.CORE_OFF)
        return try {
            operation(node)
        } catch (_: CoreException.NotRunning) {
            adminError(CatalogLineageWire.CORE_OFF)
        } catch (_: CoreException.Stopped) {
            adminError(CatalogLineageWire.CORE_OFF)
        }
    }

    /** The default [Json] refuses unknown fields, as the other node routes do. */
    private inline fun <reified T> decode(params: JsonObject?): T = try {
        Json.decodeFromJsonElement<T>(params ?: adminError(CatalogLineageWire.INVALID_PARAMS))
    } catch (_: SerializationException) {
        adminError(CatalogLineageWire.INVALID_PARAMS)
    } catch (_: IllegalArgumentException) {
        adminError(CatalogLineageWire.INVALID_PARAMS)
    }
}
