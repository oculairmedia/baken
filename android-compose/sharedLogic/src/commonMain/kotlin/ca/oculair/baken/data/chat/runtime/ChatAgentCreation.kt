package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.AgentCreateParams
import ca.oculair.baken.data.model.BlockCreateParams
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.model.withCatalogModelRouting
import kotlinx.collections.immutable.persistentListOf

/** Apply starter defaults only for omitted choices, then resolve the catalog route. */
fun AgentCreateParams.forChatCreation(selection: String?, catalog: List<LlmModel>): AgentCreateParams {
    val agentName = name?.ifBlank { null } ?: "New agent"
    return copy(
        name = agentName,
        model = selection ?: model,
        includeBaseTools = includeBaseTools ?: true,
        memoryBlocks = memoryBlocks ?: persistentListOf(
            BlockCreateParams(label = "human", value = "The user has not shared details yet."),
            BlockCreateParams(label = "persona", value = "I am $agentName, a helpful assistant."),
        ),
    ).withCatalogModelRouting(catalog)
}
