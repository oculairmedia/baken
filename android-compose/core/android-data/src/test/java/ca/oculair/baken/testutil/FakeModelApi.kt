package ca.oculair.baken.testutil

import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.unavailable
import ca.oculair.baken.data.api.ApiException
import ca.oculair.baken.data.repository.api.ModelRemoteSource
import ca.oculair.baken.data.model.EmbeddingModel
import ca.oculair.baken.data.model.LlmModel

open class FakeModelApi : ModelRemoteSource by unavailable<ModelRemoteSource>(SessionRoute.MODELS) {
    var llmModels = mutableListOf<LlmModel>()
    var embeddingModels = mutableListOf<EmbeddingModel>()
    var shouldFail = false
    val calls = mutableListOf<String>()

    override suspend fun listLlmModels(): List<LlmModel> {
        calls.add("listLlmModels")
        if (shouldFail) throw ApiException(500, "Server error")
        return llmModels.toList()
    }

    override suspend fun listEmbeddingModels(): List<EmbeddingModel> {
        calls.add("listEmbeddingModels")
        if (shouldFail) throw ApiException(500, "Server error")
        return embeddingModels.toList()
    }
}
