package ca.oculair.baken.data.repository

import ca.oculair.baken.data.backend.RemoteRoute
import ca.oculair.baken.data.model.EmbeddingModel
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.model.ModelCatalogNormalizer
import ca.oculair.baken.data.repository.api.IModelRepository
import ca.oculair.baken.data.repository.api.ModelIrohSource
import ca.oculair.baken.data.repository.api.ModelRemoteSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Phase 5l: platform-neutral cached model catalog repository. */
open class CachedModelRepository(
    private val remote: RemoteRoute<ModelRemoteSource>,
    private val irohModelSource: ModelIrohSource? = null,
) : IModelRepository {
    private val _llmModels = MutableStateFlow<List<LlmModel>>(emptyList())
    override val llmModels: StateFlow<List<LlmModel>> = _llmModels.asStateFlow()

    private val _embeddingModels = MutableStateFlow<List<EmbeddingModel>>(emptyList())
    override val embeddingModels: StateFlow<List<EmbeddingModel>> = _embeddingModels.asStateFlow()

    override suspend fun refreshLlmModels() {
        val irohSource = irohModelSource
        if (irohSource != null && irohSource.shouldUseIroh()) {
            _llmModels.update { ModelCatalogNormalizer.normalize(irohSource.listLlmModels()) }
            return
        }
        _llmModels.update { ModelCatalogNormalizer.normalize(remote.source().listLlmModels()) }
    }

    override suspend fun refreshEmbeddingModels() {
        val irohSource = irohModelSource
        if (irohSource != null && irohSource.shouldUseIroh()) {
            _embeddingModels.update { irohSource.listEmbeddingModels() }
            return
        }
        _embeddingModels.update { remote.source().listEmbeddingModels() }
    }
}
