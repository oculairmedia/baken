package ca.oculair.baken.runtime.local.modelcatalog

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import ca.oculair.baken.data.pairing.journey.DeviceCapacity
import ca.oculair.baken.data.repository.api.ISettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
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

fun shouldPublishEmbeddedModelProgress(
    previousBytesDownloaded: Long?,
    bytesDownloaded: Long,
    totalBytes: Long?,
): Boolean {
    val minDelta = totalBytes?.takeIf { it > 0L }?.let {
        (it / EMBEDDED_MODEL_PROGRESS_UPDATE_STEPS).coerceAtLeast(MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES)
    } ?: MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES
    return previousBytesDownloaded == null ||
        bytesDownloaded >= (totalBytes ?: Long.MAX_VALUE) ||
        bytesDownloaded - previousBytesDownloaded >= minDelta
}

fun sanitizeEmbeddedModelDownloadFailure(message: String?): String {
    val firstLine = message
        ?.lineSequence()
        ?.firstOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: return "Download failed."
    val lower = firstLine.lowercase()
    if (lower.contains("outofmemory") || lower.contains("out of memory") || lower.contains("failed to allocate")) {
        return "Download failed because the app ran out of memory. Please retry after closing other apps."
    }
    return firstLine.take(MAX_EMBEDDED_MODEL_FAILURE_MESSAGE_CHARS)
}

private const val MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES = 1L * 1024L * 1024L
private const val EMBEDDED_MODEL_PROGRESS_UPDATE_STEPS = 100L
private const val MAX_EMBEDDED_MODEL_FAILURE_MESSAGE_CHARS = 160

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

@Singleton
class AssetEmbeddedModelRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settingsRepository: ISettingsRepository,
) : EmbeddedModelRepository {
    override val capacity: DeviceCapacity
        get() = DeviceCapacity(totalRam, context.filesDir.usableSpace, entries.associate { it.modelId to it.estimatedPeakMemoryInBytes })

    override fun metered(): Boolean = wifiNetwork() == null

    override suspend fun awaitWifi() {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: kotlinx.coroutines.awaitCancellation()
        callbackFlow {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                    if (!metered()) trySend(Unit)
                }
            }
            manager.registerDefaultNetworkCallback(callback)
            if (!metered()) trySend(Unit)
            awaitClose { manager.unregisterNetworkCallback(callback) }
        }.first()
    }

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

    override suspend fun download(entry: EmbeddedModelCatalogEntry) = transfer(entry, null)

    override suspend fun downloadOnWifi(entry: EmbeddedModelCatalogEntry) {
        val network = checkNotNull(wifiNetwork()) { "wifi_lost" }
        transfer(entry, network)
    }

    private fun wifiNetwork(): android.net.Network? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return manager.activeNetwork?.takeIf {
            val caps = manager.getNetworkCapabilities(it)
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true &&
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }
    }

    private suspend fun transfer(entry: EmbeddedModelCatalogEntry, network: android.net.Network?) = withContext(Dispatchers.IO) {
        cleaned
        require(entry.isSupported) { entry.unsupportedReason ?: "Model is not supported by the embedded runtime." }
        val url = entry.downloadUrl?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No download URL is configured for ${entry.name}.")
        val targetDirectory = File(context.filesDir, MODEL_DIRECTORY).apply { mkdirs() }
        val target = File(targetDirectory, entry.modelFile)
        val temp = File(targetDirectory, "${entry.modelFile}.${System.nanoTime()}.tmp")
        check(entry.fitsDevice(totalRam, context.filesDir.usableSpace)) {
            "Not enough RAM or storage is available for ${entry.name}."
        }
        val state = stateFor(entry)
        state.value = EmbeddedModelDownloadState.Downloading(bytesDownloaded = 0L, totalBytes = entry.sizeInBytes)
        publishCatalog()
        try {
            streamDownloadToFile(
                network = network,
                url = url,
                target = temp,
                expectedTotalBytes = entry.sizeInBytes,
                state = state,
            )
            if (!currentCoroutineContext().isActive || state.value == EmbeddedModelDownloadState.Cancelled) throw CancellationException()
            if (temp.length() == 0L) throw IllegalStateException("Downloaded model file is empty.")
            entry.checksumSha256?.takeIf { it.isNotBlank() }?.let { expected ->
                val actual = temp.sha256()
                if (!actual.equals(expected, ignoreCase = true)) {
                    throw IllegalStateException("Downloaded checksum did not match the catalog metadata.")
                }
            }
            if (state.value == EmbeddedModelDownloadState.Cancelled) throw CancellationException()
            check(temp.renameTo(target)) { "Not enough storage to install the model." }
            state.value = EmbeddedModelDownloadState.Downloaded(target.absolutePath)
        } catch (e: CancellationException) {
            temp.delete()
            state.value = EmbeddedModelDownloadState.Cancelled
            throw e
        } catch (e: Exception) {
            temp.delete()
            val reason = if (network != null && network != wifiNetwork()) "wifi_lost" else sanitizeEmbeddedModelDownloadFailure(e.message)
            state.value = EmbeddedModelDownloadState.Failed(reason)
        } finally {
            publishCatalog()
        }
    }

    override fun cancel(entry: EmbeddedModelCatalogEntry) {
        stateFor(entry).value = EmbeddedModelDownloadState.Cancelled
        publishCatalog()
    }

    override fun localPathFor(entry: EmbeddedModelCatalogEntry): String? {
        val target = File(File(context.filesDir, MODEL_DIRECTORY), entry.modelFile)
        return target.takeIf { it.isFile && it.length() == entry.sizeInBytes }?.absolutePath
    }

    private suspend fun streamDownloadToFile(
        network: android.net.Network?,
        url: String,
        target: File,
        expectedTotalBytes: Long?,
        state: MutableStateFlow<EmbeddedModelDownloadState>,
    ) {
        val connection = ((network?.openConnection(URL(url)) ?: URL(url).openConnection()) as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            huggingFaceTokenFor(url)?.let { token -> setRequestProperty("Authorization", "Bearer $token") }
        }
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException(embeddedModelDownloadFailureMessage(url, status))
            }
            val totalBytes = connection.contentLengthLong.takeIf { it > 0L } ?: expectedTotalBytes
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var downloaded = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    while (currentCoroutineContext().isActive) {
                        if (state.value == EmbeddedModelDownloadState.Cancelled) throw CancellationException()
                        if (network != null && downloaded % (1024 * 1024) == 0L) check(network == wifiNetwork()) { "wifi_lost" }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        publishProgress(state, downloaded, totalBytes)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private val totalRam by lazy { ActivityManager.MemoryInfo().apply {
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(this)
    }.totalMem }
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

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    private companion object {
        private const val MODEL_DIRECTORY = "embedded-lettacode/models"
    }
}

internal fun cleanPartialModels(directory: File, names: Set<String>) {
    directory.listFiles()?.forEach { file ->
        val base = file.name.removeSuffix(".tmp")
        if (file.extension == "tmp" && base.substringBeforeLast('.') in names && base.substringAfterLast('.').toLongOrNull() != null) {
            file.delete()
        }
    }
}
