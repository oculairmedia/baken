package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.EmbeddingModel
import ca.oculair.baken.data.model.LlmModel
import kotlinx.coroutines.flow.StateFlow

interface IModelRepository {
    val llmModels: StateFlow<List<LlmModel>>
    val embeddingModels: StateFlow<List<EmbeddingModel>>
    suspend fun refreshLlmModels()
    suspend fun refreshEmbeddingModels()
}
