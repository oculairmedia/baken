package ca.oculair.baken.ui.screens.pairing

import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.pairing.journey.SetUpModels
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelCatalogItem
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelDownloadState
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The phone's on-device model catalog, as the first-open journey offers it: the same models, downloads and files
 * Settings' local backend section uses ([EmbeddedModelRepository]).
 */
class AndroidSetUpModels(private val repository: EmbeddedModelRepository, private val scope: CoroutineScope) : SetUpModels {
    override val capacity get() = repository.capacity

    override suspend fun awaitWifi() = repository.awaitWifi()

    override fun metered(): Boolean = repository.metered()

    /** Downloads that failed before the catalog could report them (thrown, e.g. not enough storage), by model id. */
    private val thrown = MutableStateFlow<Map<String, String>>(emptyMap())

    override val models: StateFlow<List<SetUpModel>> = combine(repository.catalog, thrown) { items, failures ->
        items.filter(::available).map { item ->
            val model = modelOf(item)
            failures[model.id]?.takeIf { model.state !is SetUpModel.State.Ready }
                ?.let { model.copy(state = SetUpModel.State.Failed(it)) } ?: model
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    private fun available(item: EmbeddedModelCatalogItem): Boolean {
        if (!item.entry.isSupported) return false
        if (item.state is EmbeddedModelDownloadState.Downloaded) return true
        return !item.entry.requiresAuth && !item.entry.downloadUrl.isNullOrBlank()
    }

    /** Loads the catalog before offering the on-device path. */
    override suspend fun refresh() = repository.refresh()

    /** Starts (or retries) [model]'s download; one that throws shows as failed, with Download to try again. */
    override fun download(model: SetUpModel) = start(model, false)

    override fun downloadOnWifi(model: SetUpModel) = start(model, true)

    private fun start(model: SetUpModel, wifiOnly: Boolean) {
        val entry = entryOf(model) ?: return
        thrown.update { it - model.id }
        scope.launch {
            try {
                if (wifiOnly) repository.downloadOnWifi(entry) else repository.download(entry)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                thrown.update { it + (model.id to (failure.message ?: DOWNLOAD_FAILED)) }
            }
        }
    }

    override fun cancel(model: SetUpModel) {
        entryOf(model)?.let(repository::cancel)
    }

    /** The catalog entry behind [model], with its file on the device when it is ready. */
    fun itemOf(model: SetUpModel): EmbeddedModelCatalogItem? = repository.catalog.value.firstOrNull { it.entry.modelId == model.id }

    private fun entryOf(model: SetUpModel) = itemOf(model)?.entry

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val DOWNLOAD_FAILED = "The download did not start. Try again."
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
