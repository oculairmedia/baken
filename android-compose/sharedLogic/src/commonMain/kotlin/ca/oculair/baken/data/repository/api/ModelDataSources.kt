package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.EmbeddingModel
import ca.oculair.baken.data.model.LlmModel

interface ModelRemoteSource {
    suspend fun listLlmModels(): List<LlmModel>
    suspend fun listEmbeddingModels(): List<EmbeddingModel>
}

interface ModelIrohSource {
    fun shouldUseIroh(): Boolean
    suspend fun listLlmModels(): List<LlmModel>
    suspend fun listEmbeddingModels(): List<EmbeddingModel>
}
