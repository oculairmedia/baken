package com.letta.mobile.data.repository.iroh

import com.letta.mobile.data.catalog.lineage.CatalogLineageWire
import com.letta.mobile.data.chat.branch.CatalogLineageException
import com.letta.mobile.data.chat.branch.CatalogLineageLink
import com.letta.mobile.data.chat.runtime.ChatGateway
import com.letta.mobile.data.transport.api.IChannelTransport
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The lineage routes of a gateway to an Iroh host; null for a backend without a catalog (App Server, REST). */
fun ChatGateway.catalogLineageLinkOrNull(): CatalogLineageLink? = (this as? IrohAdminRpcChatGateway)?.catalogLineageLink

/** This transport's `catalog.lineage.*` routes (catalog-v1 §6.4), available when the host advertised them. */
fun IChannelTransport.catalogLineageLink(): CatalogLineageLink = object : CatalogLineageLink {
    override val supported: Boolean get() = CatalogLineageWire.CAPABILITY in hostCapabilities

    override suspend fun call(method: String, params: JsonObject): JsonElement? {
        val response = adminRpc(method = method, path = "", body = params.toString())
        if (!response.success) throw CatalogLineageException(response.error ?: "$method failed")
        return response.result
    }
}
