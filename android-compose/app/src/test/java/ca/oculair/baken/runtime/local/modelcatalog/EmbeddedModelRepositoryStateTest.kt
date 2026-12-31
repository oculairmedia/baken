package ca.oculair.baken.runtime.local.modelcatalog

import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.pairing.journey.device.ModelTransfer
import ca.oculair.baken.data.pairing.journey.device.cleanPartialModels
import ca.oculair.baken.data.pairing.journey.device.sanitizeEmbeddedModelDownloadFailure
import ca.oculair.baken.data.pairing.journey.device.shouldPublishEmbeddedModelProgress
import android.app.ActivityManager
import org.robolectric.shadows.ShadowNetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.content.Context
import org.robolectric.Shadows.shadowOf
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import ca.oculair.baken.testutil.FakeSettingsRepository
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@Tag("unit")
class EmbeddedModelRepositoryStateTest {
    @Test
    fun duplicatesJoinAndMobileReplacesWifi() = runTest {
        val slot = ModelTransfer(this)
        var calls = 0
        val wifi = slot.start(true) { calls++; kotlinx.coroutines.awaitCancellation() }
        testScheduler.runCurrent()
        assertTrue(wifi === slot.start(true) { calls++ })
        slot.start(false) { calls++ }.join()
        assertTrue(wifi.isCompleted && wifi.isCancelled && calls == 2)
    }

    @Test
    fun costUsesVpnUnderlayAndNotTransport() {
        val wifi = link(true, TRANSPORT_WIFI)
        val mobile = link(false, TRANSPORT_CELLULAR)
        val links = listOf(wifi, mobile)
        assertTrue(ModelNetwork.accepts(link(true, TRANSPORT_VPN, TRANSPORT_WIFI), links))
        assertTrue(ModelNetwork.accepts(link(false, TRANSPORT_VPN, TRANSPORT_WIFI), links))
        assertTrue(!ModelNetwork.accepts(link(false, TRANSPORT_VPN, TRANSPORT_CELLULAR), listOf(mobile)))
        assertTrue(!ModelNetwork.accepts(link(false, TRANSPORT_VPN, TRANSPORT_WIFI, TRANSPORT_CELLULAR), links))
        assertTrue(!ModelNetwork.accepts(link(false, TRANSPORT_VPN), links))
        assertTrue(ModelNetwork.accepts(wifi, emptyList()))
        assertTrue(ModelNetwork.accepts(link(true, TRANSPORT_ETHERNET), emptyList()))
        assertTrue(!ModelNetwork.accepts(link(false, TRANSPORT_WIFI), links))
    }

    private fun link(free: Boolean, vararg types: Int) = ShadowNetworkCapabilities.newInstance().apply {
        val shadow = shadowOf(this)
        shadow.addCapability(NET_CAPABILITY_INTERNET)
        if (TRANSPORT_VPN in types) shadow.removeCapability(NET_CAPABILITY_NOT_VPN)
        else shadow.addCapability(NET_CAPABILITY_NOT_VPN)
        if (free) shadow.addCapability(NET_CAPABILITY_NOT_METERED)
        types.forEach { shadow.addTransportType(it) }
    }

    @Test
    fun oddReadsStillRecheckCostOnTheSameRoute() = runTest {
        val file = File.createTempFile("model", ".tmp")
        val input = object : java.io.ByteArrayInputStream(ByteArray(2_000_000)) {
            override fun read(bytes: ByteArray, offset: Int, length: Int) = super.read(bytes, offset, minOf(length, 3001))
        }
        val checks = mutableListOf<Long>()
        try {
            ca.oculair.baken.data.pairing.journey.device.copyModelFile(input, file) { count ->
                checks += count
                check(ModelNetwork.accepts(link(count == 0L, TRANSPORT_WIFI), emptyList()))
            }
            error("completed on mobile data")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.toString(), checks.last() in 1_048_577L..1_051_577L)
        } finally {
            file.delete()
        }
    }

    @Test
    fun removeOnlyAbandonedTransfers() {
        val folder = java.nio.file.Files.createTempDirectory("model").toFile()
        try {
            val files = listOf("one.123.tmp", "one", "one.notes.tmp").map { File(folder, it).apply { createNewFile() } }
            cleanPartialModels(folder, setOf("one"))
            assertEquals(files.drop(1), files.filter { it.exists() })
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun downloadStates_representProgressCancelFailureAndDownloaded() {
        val progress = EmbeddedModelDownloadState.Downloading(bytesDownloaded = 512L, totalBytes = 1024L)
        val cancelled = EmbeddedModelDownloadState.Cancelled
        val failed = EmbeddedModelDownloadState.Failed("network unavailable")
        val downloaded = EmbeddedModelDownloadState.Downloaded("/data/model.litertlm")

        assertEquals(512L, progress.bytesDownloaded)
        assertEquals(1024L, progress.totalBytes)
        assertEquals(EmbeddedModelDownloadState.Cancelled, cancelled)
        assertEquals("network unavailable", failed.message)
        assertEquals("/data/model.litertlm", downloaded.localPath)
    }

    @Test
    fun shouldPublishEmbeddedModelProgress_coalescesSmallProgressUpdates() {
        assertEquals(true, shouldPublishEmbeddedModelProgress(null, 8L * 1024L, 256L * 1024L * 1024L))
        assertEquals(false, shouldPublishEmbeddedModelProgress(0L, 8L * 1024L, 256L * 1024L * 1024L))
        assertEquals(true, shouldPublishEmbeddedModelProgress(0L, 3L * 1024L * 1024L, 256L * 1024L * 1024L))
        assertEquals(true, shouldPublishEmbeddedModelProgress(3L * 1024L * 1024L, 256L * 1024L * 1024L, 256L * 1024L * 1024L))
    }

    @Test
    fun assetRepositoryDownloadProgress_republishesCatalogWithCoalescedDownloadingState() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val totalBytes = 2L * 1024L * 1024L
        server.createContext("/model.litertlm") { exchange ->
            exchange.sendResponseHeaders(200, totalBytes)
            exchange.responseBody.use { output ->
                val chunk = ByteArray(8 * 1024)
                var written = 0L
                while (written < totalBytes) {
                    output.write(chunk)
                    output.flush()
                    written += chunk.size
                }
            }
        }
        server.start()
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            shadowOf(context.getSystemService(ActivityManager::class.java)!!).setMemoryInfo(
                ActivityManager.MemoryInfo().apply { totalMem = 16L shl 30 },
            )
            val repository = AssetEmbeddedModelRepository(
                context = context,
                settingsRepository = FakeSettingsRepository(),
                processScope = this,
            )
            repository.refresh()
            val entry = repository.catalog.value.first().entry.copy(
                sizeInBytes = totalBytes,
                checksumSha256 = null,
                downloadUrl = "http://127.0.0.1:${server.address.port}/model.litertlm",
                requiresAuth = false,
            )
            File(File(context.filesDir, "embedded-lettacode/models"), entry.modelFile).delete()

            repository.catalog.test {
                awaitItem()
                val download = launch(Dispatchers.IO) { repository.download(entry) }
                var progress: EmbeddedModelDownloadState.Downloading? = null
                while (progress == null) {
                    val downloading = awaitItem().first().state as? EmbeddedModelDownloadState.Downloading
                    if (downloading != null && downloading.bytesDownloaded > 0L) {
                        progress = downloading
                    }
                }
                val publishedProgress = requireNotNull(progress)
                assertTrue(publishedProgress.bytesDownloaded >= 1024L * 1024L)
                assertEquals(totalBytes, publishedProgress.totalBytes)
                cancelAndIgnoreRemainingEvents()
                download.join()
            }
        } finally {
            server.stop(0)
        }
    }

    /** An error, not an exception: it must end as a failed download, not in the process-wide handler. */
    @Test
    fun runningOutOfMemoryIsAFailedDownload() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(ActivityManager::class.java)!!).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { totalMem = 16L shl 30 },
        )
        val settings = object : ISettingsRepository by FakeSettingsRepository() {
            override val huggingFaceToken get() = throw OutOfMemoryError()
        }
        val repository = AssetEmbeddedModelRepository(context, settings, this)
        repository.refresh()
        val entry = repository.catalog.value.first().entry.copy(downloadUrl = "https://huggingface.co/model.litertlm", requiresAuth = false)
        repository.download(entry)
        val state = repository.catalog.value.first().state
        assertTrue(state is EmbeddedModelDownloadState.Failed && "out of memory" in state.message)
        val left = File(context.filesDir, "embedded-lettacode/models").listFiles().orEmpty().filter { it.extension == "tmp" }
        assertEquals(emptyList<File>(), left)
    }

    @Test
    fun truncatedModelIsNotReadyEvenIfFileExists() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(ActivityManager::class.java)!!).setMemoryInfo(ActivityManager.MemoryInfo())
        val repository = AssetEmbeddedModelRepository(context, FakeSettingsRepository(), this)
        val file = File(context.filesDir, "embedded-lettacode/models/gemma-4-E2B-it.litertlm")
        file.parentFile!!.mkdirs()
        try {
            file.writeText("downloaded")
            repository.refresh()
            val item = repository.catalog.value.single { it.entry.modelFile == file.name }
            assertTrue(item.state !is EmbeddedModelDownloadState.Downloaded)
            assertEquals(file.absolutePath, repository.localPathFor(item.entry.copy(checksumSha256 = null)))
            repository.download(item.entry.copy(estimatedPeakMemoryInBytes = Long.MAX_VALUE))
            assertTrue(repository.catalog.value.first().state is EmbeddedModelDownloadState.Failed)
        } finally {
            file.delete()
        }
    }

    @Test
    fun sanitizeEmbeddedModelDownloadFailure_keepsFailureMessageShortAndSingleLine() {
        val hugeMessage = "first line with safe context" + "x".repeat(500) + "\nsecret-token\nstack trace"

        val sanitized = sanitizeEmbeddedModelDownloadFailure(hugeMessage)

        assertEquals(160, sanitized.length)
        assertEquals(false, sanitized.contains("secret-token"))
        assertEquals("Download failed.", sanitizeEmbeddedModelDownloadFailure(null))
    }
}
