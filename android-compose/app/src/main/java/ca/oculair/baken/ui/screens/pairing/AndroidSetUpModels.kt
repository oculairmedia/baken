package ca.oculair.baken.ui.screens.pairing

import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.pairing.journey.SetUpModels
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelCatalogItem
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelDownloadState
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The phone's on-device model catalog, as the first-open journey offers it: the same models, downloads and files
 * Settings' local backend section uses ([EmbeddedModelRepository]).
 */
class AndroidSetUpModels(private val repository: EmbeddedModelRepository, private val scope: CoroutineScope) : SetUpModels {
    override val models: StateFlow<List<SetUpModel>> = repository.catalog
        .map { items -> items.filter { it.entry.isSupported && !it.entry.requiresAuth }.map(::modelOf) }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    /** Loads the catalog; the model step calls it when it shows. */
    override suspend fun refresh() = repository.refresh()

    override fun download(model: SetUpModel) {
        val entry = entryOf(model) ?: return
        scope.launch { repository.download(entry) }
    }

    override fun cancel(model: SetUpModel) {
        entryOf(model)?.let(repository::cancel)
    }

    /** The catalog entry behind [model], with its file on the device when it is ready. */
    fun itemOf(model: SetUpModel): EmbeddedModelCatalogItem? = repository.catalog.value.firstOrNull { it.entry.modelId == model.id }

    private fun entryOf(model: SetUpModel) = itemOf(model)?.entry

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }

    private fun modelOf(item: EmbeddedModelCatalogItem) = SetUpModel(
        id = item.entry.modelId,
        name = item.entry.name,
        sizeBytes = item.entry.sizeInBytes,
        state = when (val state = item.state) {
            is EmbeddedModelDownloadState.Downloaded -> SetUpModel.State.Ready
            is EmbeddedModelDownloadState.Downloading -> SetUpModel.State.Downloading(
                state.totalBytes?.takeIf { it > 0 }?.let { state.bytesDownloaded.toFloat() / it },
            )
            is EmbeddedModelDownloadState.Failed -> SetUpModel.State.Failed(state.message)
            EmbeddedModelDownloadState.Idle, EmbeddedModelDownloadState.Cancelled -> SetUpModel.State.NotDownloaded
        },
    )
}
