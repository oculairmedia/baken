package ca.oculair.baken.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class IdentityProperty(
    val key: String,
    val value: JsonElement,
    val type: String,
)

@Serializable
data class Identity(
    val id: IdentityId,
    @SerialName("identifier_key") val identifierKey: String,
    val name: String,
    @SerialName("identity_type") val identityType: String,
    @SerialName("project_id") val projectId: ProjectId? = null,
    @SerialName("agent_ids") val agentIds: List<AgentId> = emptyList(),
    @SerialName("block_ids") val blockIds: List<BlockId> = emptyList(),
    @SerialName("organization_id") val organizationId: String? = null,
    val properties: List<IdentityProperty> = emptyList(),
)
