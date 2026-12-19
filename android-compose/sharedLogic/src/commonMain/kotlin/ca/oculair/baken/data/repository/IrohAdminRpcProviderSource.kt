package ca.oculair.baken.data.repository

import ca.oculair.baken.data.model.Provider
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Provider reads over the Iroh admin RPC control channel.
 *
 * P4 purity client batch (letta-mobile): server handlers exist (ModelAdminHandlers
 * registers provider.list); this is the client wiring.
 */
class IrohAdminRpcProviderSource(
    private val channelTransport: IChannelTransport,
    private val settingsRepository: ISettingsRepository,
    private val json: Json = LettaJson.adminRpc,
) : ca.oculair.baken.data.repository.api.ProviderIrohSource {
    override fun shouldUseIroh(): Boolean =
        settingsRepository.activeBackendUsesChannel()

    override suspend fun listProviders(): List<Provider> {
        val response = channelTransport.adminRpc(
            method = "provider.list",
            path = "/v1/providers",
            body = "{}",
        )
        if (!response.success) error(response.error ?: "Iroh admin_rpc provider.list failed")
        val result = response.result ?: return emptyList()
        return json.decodeFromJsonElement(ListSerializer(Provider.serializer()), result)
    }
}
