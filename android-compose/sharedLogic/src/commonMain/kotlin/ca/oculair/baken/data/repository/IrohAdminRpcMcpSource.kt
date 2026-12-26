package ca.oculair.baken.data.repository

import ca.oculair.baken.data.model.McpServer
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * MCP server reads over the Iroh admin RPC control channel.
 *
 * P4 purity client batch (letta-mobile): server handlers exist (McpAdminHandlers
 * registers mcp.list); this is the client wiring.
 */
internal class IrohAdminRpcMcpSource(
    private val channelTransport: IChannelTransport,
    private val settingsRepository: ISettingsRepository,
    private val json: Json = LettaJson.adminRpc,
) : ca.oculair.baken.data.repository.api.McpServerIrohSource {
    override fun shouldUseIroh(): Boolean =
        settingsRepository.activeBackendUsesChannel()

    override suspend fun listMcpServers(): List<McpServer> {
        val response = channelTransport.adminRpc(
            method = "mcp.list",
            path = "/v1/mcp/servers",
            body = "{}",
        )
        if (!response.success) error(response.error ?: "Iroh admin_rpc mcp.list failed")
        val result = response.result ?: return emptyList()
        return json.decodeFromJsonElement(ListSerializer(McpServer.serializer()), result)
    }
}
