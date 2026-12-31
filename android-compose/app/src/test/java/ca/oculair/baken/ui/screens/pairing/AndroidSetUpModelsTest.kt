package ca.oculair.baken.ui.screens.pairing

import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelCatalogEntry
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelCatalogItem
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelDefaultConfig
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelDownloadState
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelRepository
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Choose a model to finish" over the phone's catalog: a download that fails before it starts says so and retries. */
class AndroidSetUpModelsTest {
    private val entry = EmbeddedModelCatalogEntry(
        name = "Gemma test",
        modelId = "google/gemma-test-litert-lm",
        modelFile = "gemma-test.litertlm",
        sizeInBytes = 1024L,
        estimatedPeakMemoryInBytes = 2048L,
        defaultConfig = EmbeddedModelDefaultConfig(maxTokens = 8192, accelerators = listOf("cpu")),
        taskTypes = listOf("chat"),
        downloadUrl = "https://example.invalid/gemma.litertlm",
    )

    private inner class Repository : EmbeddedModelRepository {
        var waited = false
        override suspend fun awaitWifi() { waited = true }
        override fun metered() = true
        var failure: Exception? = IOException("Not enough storage")
        var downloads = 0
        val state = MutableStateFlow(listOf(EmbeddedModelCatalogItem(entry, EmbeddedModelDownloadState.Idle)))
        override val catalog: StateFlow<List<EmbeddedModelCatalogItem>> = state
        override suspend fun refresh() = Unit
        override suspend fun download(entry: EmbeddedModelCatalogEntry) {
            downloads += 1
            failure?.let { throw it }
            state.value = listOf(EmbeddedModelCatalogItem(entry, EmbeddedModelDownloadState.Downloaded("/models/gemma.litertlm")))
        }
        override fun cancel(entry: EmbeddedModelCatalogEntry) = Unit
        override fun localPathFor(entry: EmbeddedModelCatalogEntry): String? = null
    }

    @Test
    fun wifiDownloadNeverFallsBackToMobile() = runTest {
        val repository = Repository()
        val models = AndroidSetUpModels(repository, backgroundScope)
        val watching = backgroundScope.launch { models.models.collect {} }
        testScheduler.runCurrent()
        models.downloadOnWifi(models.models.value.single())
        testScheduler.runCurrent()
        models.awaitWifi()
        assertTrue(repository.waited)
        assertEquals(0, repository.downloads)
        assertEquals(SetUpModel.State.Failed("wifi_lost"), models.models.value.single().state)
        watching.cancel()
    }

    @Test
    fun setupOnlyShowsPublicDownloadsOrFilesAlreadyOnThePhone() = runTest {
        val repository = Repository()
        val gated = entry.copy(requiresAuth = true)
        val idle = EmbeddedModelDownloadState.Idle
        repository.state.value = listOf(
            EmbeddedModelCatalogItem(gated, idle),
            EmbeddedModelCatalogItem(entry.copy(downloadUrl = null), idle),
            EmbeddedModelCatalogItem(entry.copy(downloadUrl = " "), idle),
            EmbeddedModelCatalogItem(entry.copy(modelFile = "sample.task"), idle),
        )
        val models = AndroidSetUpModels(repository, backgroundScope)
        assertTrue(models.metered())
        val watching = backgroundScope.launch { models.models.collect {} }
        testScheduler.runCurrent()
        assertTrue(models.models.value.isEmpty())

        repository.state.value = listOf(EmbeddedModelCatalogItem(gated, EmbeddedModelDownloadState.Downloaded("/models/gemma.litertlm")))
        testScheduler.runCurrent()
        assertEquals(SetUpModel.State.Ready, models.models.value.single().state)
        watching.cancel()
    }

    @Test
    fun aDownloadThatThrowsBeforeStreamingShowsAFailureAndCanBeRetried() = runTest {
        val repository = Repository()
        val models = AndroidSetUpModels(repository, backgroundScope)
        assertTrue(models.metered())
        val watching = backgroundScope.launch { models.models.collect {} }
        testScheduler.runCurrent()
        val model = models.models.value.single()

        models.download(model)
        testScheduler.runCurrent()
        val failed = models.models.value.single().state
        assertTrue("a thrown download is a visible failure: $failed", failed is SetUpModel.State.Failed)
        assertEquals("Not enough storage", (failed as SetUpModel.State.Failed).message)

        repository.failure = null
        models.download(models.models.value.single())
        testScheduler.runCurrent()
        watching.cancel()
        assertEquals(2, repository.downloads)
        assertEquals(SetUpModel.State.Ready, models.models.value.single().state)
    }
}
