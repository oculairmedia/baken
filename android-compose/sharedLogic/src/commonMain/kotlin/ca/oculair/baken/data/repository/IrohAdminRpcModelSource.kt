package ca.oculair.baken.data.repository

import ca.oculair.baken.data.model.AppServerListModelsAdapter
import ca.oculair.baken.data.model.EmbeddingModel
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

/**
 * Model-catalog reads over the Iroh admin RPC control channel.
 *
 * Same P4-purity class as [IrohAdminRpcAgentSource]: the
 * LettaApiClient choke-point hard-fails raw HTTP admin calls in `iroh://`
 * mode, so [CachedModelRepository.refreshLlmModels]'s raw `ModelApi` call threw and
 * the model picker dropdown rendered empty. The server side already registers
 * `model.list` (ModelAdminHandlers proxying `/v1/models`); this is the missing
 * client wiring.
 */
class IrohAdminRpcModelSource(
    private val channelTransport: IChannelTransport,
    private val settingsRepository: ISettingsRepository,
    // Match the raw API client Json config (explicit nulls coerced to defaults).
    private val json: Json = LettaJson.adminRpc,
) : ca.oculair.baken.data.repository.api.ModelIrohSource {
    override fun shouldUseIroh(): Boolean =
        settingsRepository.activeBackendUsesChannel()

    override suspend fun listLlmModels(): List<LlmModel> {
        val response = channelTransport.adminRpc(
            method = "model.list",
            path = "/v1/models",
            body = "{}",
        )
        if (!response.success) error(response.error ?: "Iroh admin_rpc model.list failed")
        val result = response.result ?: return emptyList()
        val array = result as? JsonArray ?: return emptyList()
        // Shared adapter — never deserialize presentation entries as LlmModel.
        return AppServerListModelsAdapter.toLlmModels(array)
    }

    override suspend fun listEmbeddingModels(): List<EmbeddingModel> {
        val response = channelTransport.adminRpc(
            method = "model.list.embedding",
            path = "/v1/models/embedding",
            body = "{}",
        )
        // Embedding models are optional over Iroh; an unregistered method or
        // failure degrades to an empty picker rather than an error screen.
        if (!response.success) return emptyList()
        val result = response.result ?: return emptyList()
        return runCatching {
            json.decodeFromJsonElement(ListSerializer(EmbeddingModel.serializer()), result)
        }.getOrDefault(emptyList())
    }
}
