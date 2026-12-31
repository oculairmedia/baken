package ca.oculair.baken.runtime.local.modelcatalog

import ca.oculair.baken.data.pairing.journey.device.cleanPartialModels
import ca.oculair.baken.data.pairing.journey.device.copyModelFile
import ca.oculair.baken.data.pairing.journey.device.sanitizeEmbeddedModelDownloadFailure
import ca.oculair.baken.data.pairing.journey.device.sha256
import ca.oculair.baken.data.pairing.journey.device.shouldPublishEmbeddedModelProgress
import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import ca.oculair.baken.data.pairing.journey.DeviceCapacity
import ca.oculair.baken.data.repository.api.ISettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The bundled on-device model catalog (asset path). */
const val EMBEDDED_MODEL_CATALOG_ASSET = "embedded-models/model_allowlist.json"

sealed interface EmbeddedModelDownloadState {
    data object Idle : EmbeddedModelDownloadState
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long?) : EmbeddedModelDownloadState
    data class Downloaded(val localPath: String) : EmbeddedModelDownloadState
    data class Failed(val message: String) : EmbeddedModelDownloadState
    data object Cancelled : EmbeddedModelDownloadState
}

data class EmbeddedModelCatalogItem(
    val entry: EmbeddedModelCatalogEntry,
    val state: EmbeddedModelDownloadState,
)

interface EmbeddedModelRepository {
    val capacity: DeviceCapacity? get() = null
    fun metered(): Boolean = false

    /** Suspend until the platform reports an unmetered route. */
    suspend fun awaitWifi() {}
    val catalog: StateFlow<List<EmbeddedModelCatalogItem>>
    suspend fun refresh()
    suspend fun downloadOnWifi(entry: EmbeddedModelCatalogEntry) {
        check(!metered()) { "wifi_lost" }
        download(entry)
    }
    suspend fun download(entry: EmbeddedModelCatalogEntry)
    fun cancel(entry: EmbeddedModelCatalogEntry)
    fun localPathFor(entry: EmbeddedModelCatalogEntry): String?
}

/** Serialize even a rapid cancel, restart, cancel sequence through the same lock. */
internal class ModelTransfer(private val scope: CoroutineScope) {
    private val serial = Mutex()
    private var running: Job? = null
    private var restricted = false

    @Synchronized
    fun start(wifi: Boolean, block: suspend () -> Unit): Job {
        running?.takeIf { it.isActive }?.let {
            if (wifi || !restricted) return it
            it.cancel()
        }
        restricted = wifi
        return scope.launch { serial.withLock { block() } }.also { running = it }
    }

    @Synchronized
    fun cancel() {
        running?.cancel()
    }

    @Synchronized
    fun publish(job: Job, block: () -> Unit) {
        job.ensureActive()
        block()
    }
}

@Singleton
class AssetEmbeddedModelRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settingsRepository: ISettingsRepository,
) : EmbeddedModelRepository {
    override val capacity: DeviceCapacity
        get() = DeviceCapacity(totalRam, context.filesDir.usableSpace, entries.associate { it.modelId to it.estimatedPeakMemoryInBytes })

    override fun metered(): Boolean = ModelNetwork.route(context) == null

    override suspend fun awaitWifi() = context.awaitModelWifi()

    private val parser = EmbeddedModelCatalogParser()
    private val entries: List<EmbeddedModelCatalogEntry> by lazy {
        context.assets.open(EMBEDDED_MODEL_CATALOG_ASSET).bufferedReader().use { parser.parse(it.readText()) }
    }
    private val downloadStates = mutableMapOf<String, MutableStateFlow<EmbeddedModelDownloadState>>()
    private val _catalog = MutableStateFlow<List<EmbeddedModelCatalogItem>>(emptyList())
    override val catalog: StateFlow<List<EmbeddedModelCatalogItem>> = _catalog.asStateFlow()

    private val cleaned by lazy {
        cleanPartialModels(File(context.filesDir, MODEL_DIRECTORY), entries.map { it.modelFile }.toSet())
    }

    override suspend fun refresh() = withContext(Dispatchers.IO) {
        cleaned
        publishCatalog()
    }

    private val transfers = mutableMapOf<String, ModelTransfer>()
    private val scope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

    @Synchronized
    private fun slot(entry: EmbeddedModelCatalogEntry) = transfers.getOrPut(entry.id) { ModelTransfer(scope) }

    override suspend fun download(entry: EmbeddedModelCatalogEntry) = slot(entry).start(false) { transfer(entry, false) }.join()

    override suspend fun downloadOnWifi(entry: EmbeddedModelCatalogEntry) = slot(entry).start(true) { transfer(entry, true) }.join()

    private suspend fun transfer(entry: EmbeddedModelCatalogEntry, wifi: Boolean) {
        val network = if (wifi) ModelNetwork.route(context) else null
        cleaned
        require(entry.isSupported) { entry.unsupportedReason ?: "Model is not supported by the embedded runtime." }
        entry.downloadUrl?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No download URL is configured for ${entry.name}.")
        val targetDirectory = File(context.filesDir, MODEL_DIRECTORY).apply { mkdirs() }
        val target = File(targetDirectory, entry.modelFile)
        val temp = File(targetDirectory, "${entry.modelFile}.${System.nanoTime()}.tmp")
        val state = stateFor(entry)
        state.value = EmbeddedModelDownloadState.Downloading(bytesDownloaded = 0L, totalBytes = entry.sizeInBytes)
        publishCatalog()
        try {
            check(entry.fitsDevice(totalRam, context.filesDir.usableSpace)) {
                "Not enough RAM or storage is available for ${entry.name}."
            }
            check(!wifi || network != null) { "wifi_lost" }
            streamDownloadToFile(network, entry, temp, state)
            if (!currentCoroutineContext().isActive || state.value == EmbeddedModelDownloadState.Cancelled) throw CancellationException()
            if (temp.length() == 0L) throw IllegalStateException("Downloaded model file is empty.")
            entry.checksumSha256?.takeIf { it.isNotBlank() }?.let { expected ->
                val actual = temp.sha256()
                if (!actual.equals(expected, ignoreCase = true)) {
                    throw IllegalStateException("Downloaded checksum did not match the catalog metadata.")
                }
            }
            slot(entry).publish(checkNotNull(currentCoroutineContext()[Job])) {
                check(temp.renameTo(target)) { "Not enough storage to install the model." }
                state.value = EmbeddedModelDownloadState.Downloaded(target.absolutePath)
            }
        } catch (e: CancellationException) {
            temp.delete()
            state.value = EmbeddedModelDownloadState.Cancelled
            throw e
        } catch (e: Exception) {
            temp.delete()
            currentCoroutineContext().ensureActive()
            val lost = network != null && network != ModelNetwork.route(context)
            val reason = if (lost) "wifi_lost" else sanitizeEmbeddedModelDownloadFailure(e.message)
            state.value = EmbeddedModelDownloadState.Failed(reason)
        } finally {
            if (!currentCoroutineContext().isActive) state.value = EmbeddedModelDownloadState.Cancelled
            publishCatalog()
        }
    }

    override fun cancel(entry: EmbeddedModelCatalogEntry) {
        slot(entry).cancel()
    }

    override fun localPathFor(entry: EmbeddedModelCatalogEntry): String? {
        val target = File(File(context.filesDir, MODEL_DIRECTORY), entry.modelFile)
        return target.takeIf { it.isFile && it.length() > 0 &&
            (entry.checksumSha256.isNullOrBlank() || it.length() == entry.sizeInBytes)
         }?.absolutePath
    }

    private suspend fun streamDownloadToFile(
        network: android.net.Network?,
        entry: EmbeddedModelCatalogEntry,
        target: File,
        state: MutableStateFlow<EmbeddedModelDownloadState>,
    ) {
        val url = checkNotNull(entry.downloadUrl)
        val connection = ((network?.openConnection(URL(url)) ?: URL(url).openConnection()) as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            huggingFaceTokenFor(url)?.let { token -> setRequestProperty("Authorization", "Bearer $token") }
        }
        val closer = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                connection.disconnect()
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException(embeddedModelDownloadFailureMessage(url, status))
            }
            val totalBytes = connection.contentLengthLong.takeIf { it > 0L } ?: entry.sizeInBytes
            connection.inputStream.use { input ->
                copyModelFile(input, target) { downloaded ->
                    if (state.value == EmbeddedModelDownloadState.Cancelled) throw CancellationException()
                    if (network != null) check(network == ModelNetwork.route(context)) { "wifi_lost" }
                    publishProgress(state, downloaded, totalBytes)
                }
            }
        } finally {
            closer.cancel()
        }
    }

    private val totalRam by lazy { ActivityManager.MemoryInfo().apply {
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(this)
    }.totalMem }
    @Synchronized
    private fun publishCatalog() {
        _catalog.value = entries.map { entry ->
            val downloadedPath = localPathFor(entry)
            val state = if (downloadedPath != null) {
                EmbeddedModelDownloadState.Downloaded(downloadedPath)
            } else {
                stateFor(entry).value
            }
            EmbeddedModelCatalogItem(entry = entry, state = state)
        }
    }

    @Synchronized
    private fun stateFor(entry: EmbeddedModelCatalogEntry): MutableStateFlow<EmbeddedModelDownloadState> =
        downloadStates.getOrPut(entry.id) { MutableStateFlow(EmbeddedModelDownloadState.Idle) }

    private fun publishProgress(
        state: MutableStateFlow<EmbeddedModelDownloadState>,
        downloaded: Long,
        totalBytes: Long?,
    ) {
        val previous = state.value as? EmbeddedModelDownloadState.Downloading
        if (shouldPublishEmbeddedModelProgress(previous?.bytesDownloaded, downloaded, totalBytes)) {
            state.value = EmbeddedModelDownloadState.Downloading(downloaded, totalBytes)
            publishCatalog()
        }
    }

    private fun huggingFaceTokenFor(url: String): String? =
        settingsRepository.huggingFaceToken.value?.takeIf { it.isNotBlank() && url.isHuggingFaceUrl() }

}

private const val MODEL_DIRECTORY = "embedded-lettacode/models"

private suspend fun Context.awaitModelWifi() {
    val manager = getSystemService(ConnectivityManager::class.java) ?: kotlinx.coroutines.awaitCancellation()
    callbackFlow<Unit> {
        val check: () -> Unit = { if (ModelNetwork.route(this@awaitModelWifi) != null) trySend(Unit) }
        val active = ModelNetwork(check)
        val underlying = ModelNetwork(check)
        manager.registerDefaultNetworkCallback(active)
        try {
            manager.registerNetworkCallback(android.net.NetworkRequest.Builder().build(), underlying)
            check()
            awaitClose { manager.unregisterNetworkCallback(underlying) }
        } finally {
            manager.unregisterNetworkCallback(active)
        }
    }.first()
}
