package ca.oculair.baken.data.model

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
data class McpServer(
    val id: McpServerId,
    @SerialName("server_name") val serverName: String,
    @SerialName("server_url") val serverUrl: String? = null,
    val command: String? = null,
    @Serializable(with = ImmutableListSerializer::class) val args: ImmutableList<String> = persistentListOf(),
    val env: Map<String, String>? = null,
    @SerialName("auth_header") val authHeader: String? = null,
    @SerialName("auth_token") val authToken: String? = null,
    @SerialName("token") val token: String? = null,
    @SerialName("custom_headers") val customHeaders: Map<String, String>? = null,
    @SerialName("type") val type: String? = null,
    @SerialName("server_type") val serverType: String? = null,
    @SerialName("mcp_server_type") val mcpServerType: String? = null,
    @SerialName("organization_id") val organizationId: String? = null,
    @SerialName("created_by_id") val createdById: String? = null,
    @SerialName("last_updated_by_id") val lastUpdatedById: String? = null,
    @SerialName("metadata_") val metadata: Map<String, JsonElement> = emptyMap(),
    val config: JsonObject? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)
