package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.wake.assets.AssetProgress
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import com.letta.mobile.data.voice.wake.assets.WakeAssetFailure
import com.letta.mobile.data.voice.wake.assets.WakeAssetHandle
import com.letta.mobile.data.voice.wake.assets.WakeAssetId
import com.letta.mobile.data.voice.wake.assets.WakeWordAsset
import com.letta.mobile.data.voice.wake.assets.WakeWordAssetState
import com.letta.mobile.data.voice.wake.assets.WakeWordAssets
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Buffer
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path
import kotlin.text.CharacterCodingException

/**
 * Fetches the host catalog and downloads its pinned openWakeWord models only after [isEnabled].
 * Model pins are host-provided; use a trusted origin because a host controls both models and pins.
 * [directory] must be an exclusive app-private directory; [remove] deletes it recursively.
 * The last verified catalog is persisted there, so cached models stay usable offline.
 * The supplied filesystem must support atomic rename.
 * Requests do not follow redirects and time out after [requestTimeoutMillis]; the caller owns the
 * HTTP engine and must call [close].
 */
class OpenWakeWordAssets(
    origin: String,
    engine: HttpClientEngine,
    private val fileSystem: FileSystem,
    private val directory: Path,
    requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    /** Whether dev-only (non-commercial) models may be offered; only debuggable builds pass true. */
    private val allowDevOnly: Boolean = false,
    private val isEnabled: () -> Boolean,
) : WakeWordAssets {
    private val base = validateOrigin(origin)
    private val timeoutMillis = requestTimeoutMillis
    private val client = HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            this.requestTimeoutMillis = timeoutMillis
            connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS
            socketTimeoutMillis = SOCKET_TIMEOUT_MILLIS
        }
    }
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<WakeWordAssetState>(WakeWordAssetState.Missing)
    private val mutableCatalog = MutableStateFlow(loadPersistedCatalog()?.offerable(allowDevOnly))

    /** Last verified host catalog: persisted from an earlier refresh, or fetched by [refreshCatalog]. */
    val catalog: StateFlow<OpenWakeWordCatalog?> = mutableCatalog

    /**
     * Fetches the current catalog after opt-in. The previous catalog is replaced only by a catalog
     * that downloads, decodes and validates; any failure keeps it, so cached models stay usable. A
     * malformed catalog is reported as [WakeAssetFailure.DIGEST_MISMATCH].
     */
    suspend fun refreshCatalog(): OpenWakeWordCatalogResult = mutex.withLock {
        if (!isEnabled()) return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.NOT_ENABLED)
        val document = try {
            download(CATALOG_FILE, MAX_CATALOG_BYTES + 1)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DOWNLOAD_FAILED)
        }
        val parsed = decodeCatalog(document)
            ?: return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DIGEST_MISMATCH)
        if (!isEnabled()) return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.NOT_ENABLED)
        val offered = parsed.offerable(allowDevOnly)
        if (offered != mutableCatalog.value) mutableState.value = WakeWordAssetState.Missing
        mutableCatalog.value = offered
        persistCatalog(document)
        OpenWakeWordCatalogResult.Ready(offered)
    }

    private fun loadPersistedCatalog(): OpenWakeWordCatalog? = try {
        val path = directory / CATALOG_FILE
        if (fileSystem.exists(path) && withinCatalogLimit(fileSystem.metadata(path).size)) {
            decodeCatalog(fileSystem.read(path) { readByteArray() })
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    private fun persistCatalog(document: ByteArray) {
        // Persistence is best effort: the fetched catalog is already in memory and verified.
        atomicWrite(CATALOG_FILE, document)
    }

    private fun whitelist(): Map<WakeAssetId, WakeWordAsset> =
        (mutableCatalog.value?.entries.orEmpty().map { it.asset } +
            listOf(OpenWakeWordSharedModels.mel, OpenWakeWordSharedModels.embedding)).associateBy { it.id }

    override val state: StateFlow<WakeWordAssetState> = mutableState

    override suspend fun ensure(required: List<WakeWordAsset>): WakeWordAssetState = mutex.withLock {
        if (!isEnabled()) return@withLock fail(WakeAssetFailure.NOT_ENABLED)
        val allowed = whitelist()
        if (required.any { allowed[it.id] != it }) return@withLock fail(WakeAssetFailure.NOT_WHITELISTED)
        val failure = try {
            provision(required.distinctBy { it.id }, required.size)
        } catch (cancelled: CancellationException) {
            mutableState.value = WakeWordAssetState.Missing
            throw cancelled
        }
        if (failure != null) return@withLock fail(failure)
        val handles = required.associate { it.id to FileWakeAssetHandle(it, fileSystem, directory / it.id.value) }
        WakeWordAssetState.Ready(ReadyWakeWordAssets(handles)).also { mutableState.value = it }
    }

    /** Ensures each asset is cached and verified, reporting progress; returns the first failure. */
    private suspend fun provision(assets: List<WakeWordAsset>, total: Int): WakeAssetFailure? {
        for ((index, asset) in assets.withIndex()) {
            if (!isEnabled()) return WakeAssetFailure.NOT_ENABLED
            mutableState.value = WakeWordAssetState.Downloading(AssetProgress(index.toFloat() / total))
            val failure = ensureOne(asset)
            if (failure != null) return failure
        }
        return null
    }

    private suspend fun ensureOne(asset: WakeWordAsset): WakeAssetFailure? {
        val destination = directory / asset.id.value
        val cached = checkedCache(asset, destination)
        if (cached != CacheResult.MISSING) return if (cached == CacheResult.VALID) null else WakeAssetFailure.STORAGE_FAILED
        val bytes = try {
            download(asset.id.value, asset.byteSize.toInt() + 1)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return WakeAssetFailure.DOWNLOAD_FAILED
        }
        if (!matches(asset, bytes)) return WakeAssetFailure.DIGEST_MISMATCH
        return store(asset, bytes)
    }

    private fun checkedCache(asset: WakeWordAsset, destination: Path): CacheResult = try {
        fileSystem.createDirectories(directory)
        val correctSize = fileSystem.exists(destination) && fileSystem.metadata(destination).size == asset.byteSize
        if (correctSize && matches(asset, fileSystem.read(destination) { readByteArray() })) {
            CacheResult.VALID
        } else {
            fileSystem.delete(destination)
            CacheResult.MISSING
        }
    } catch (_: Exception) {
        CacheResult.FAILED
    }

    private fun store(asset: WakeWordAsset, bytes: ByteArray): WakeAssetFailure? {
        if (!isEnabled()) return WakeAssetFailure.NOT_ENABLED
        return atomicWrite(asset.id.value, bytes)
    }

    /** Writes [bytes] to a temporary file and atomically renames it to [name]; null on success. */
    private fun atomicWrite(name: String, bytes: ByteArray): WakeAssetFailure? {
        val temporary = directory / (name + ".tmp")
        return try {
            fileSystem.createDirectories(directory)
            fileSystem.write(temporary) { write(bytes) }
            if (!isEnabled()) {
                WakeAssetFailure.NOT_ENABLED
            } else {
                fileSystem.atomicMove(temporary, directory / name)
                null
            }
        } catch (_: Exception) {
            WakeAssetFailure.STORAGE_FAILED
        } finally {
            try {
                fileSystem.delete(temporary)
            } catch (_: Exception) {
                // Preserve the provisioning result when cleanup also fails.
            }
        }
    }

    private suspend fun download(filename: String, limit: Int): ByteArray {
        val url = URLBuilder(base).apply { pathSegments = listOf("wakeword", filename) }.build()
        return client.prepareGet(url).execute { response ->
            check(response.status.value == 200)
            val channel = response.bodyAsChannel()
            val received = Buffer()
            val chunk = ByteArray(CHUNK_BYTES)
            try {
                while (received.size < limit) {
                    val count = channel.readAvailable(chunk, 0, minOf(chunk.size.toLong(), limit - received.size).toInt())
                    if (count < 0) break
                    received.write(chunk, 0, count)
                }
            } finally {
                channel.cancel(null)
            }
            received.readByteArray()
        }
    }

    override suspend fun remove() = mutex.withLock {
        if (fileSystem.exists(directory)) fileSystem.deleteRecursively(directory)
        mutableCatalog.value = null
        mutableState.value = WakeWordAssetState.Missing
    }

    /** Closes the HTTP client and cancels pending requests. */
    fun close() = client.close()

    private fun fail(reason: WakeAssetFailure): WakeWordAssetState =
        WakeWordAssetState.Failed(reason).also { mutableState.value = it }
}

private const val MAX_CATALOG_BYTES = 256 * 1024
private const val CATALOG_FILE = "catalog.json"
private const val CHUNK_BYTES = 16 * 1024
private const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 5L * 60 * 1000
private const val CONNECT_TIMEOUT_MILLIS = 15_000L
private const val SOCKET_TIMEOUT_MILLIS = 30_000L

private fun withinCatalogLimit(size: Long?): Boolean = size != null && size <= MAX_CATALOG_BYTES

/** Decodes and validates a catalog document; null when oversized, not UTF-8, or invalid. */
private fun decodeCatalog(document: ByteArray): OpenWakeWordCatalog? {
    if (document.size > MAX_CATALOG_BYTES) return null
    val text = try {
        document.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return null
    }
    return OpenWakeWordCatalog.parse(text)
}

/** Result of fetching and validating a host model catalog. */
sealed interface OpenWakeWordCatalogResult {
    /** The catalog available for selection. */
    data class Ready(/** Validated entries. */ val catalog: OpenWakeWordCatalog) : OpenWakeWordCatalogResult

    /** The catalog was not made available. */
    data class Failed(/** Why it could not be fetched or validated. */ val failure: WakeAssetFailure) : OpenWakeWordCatalogResult
}

private enum class CacheResult { VALID, MISSING, FAILED }

private class FileWakeAssetHandle(
    override val asset: WakeWordAsset,
    private val fileSystem: FileSystem,
    private val path: Path,
) : WakeAssetHandle {
    override suspend fun bytes(): ByteArray {
        check(fileSystem.metadata(path).size == asset.byteSize) { "Wake asset no longer matches its pinned size" }
        return fileSystem.read(path) { readByteArray() }.also {
            check(matches(asset, it)) { "Wake asset no longer matches its pinned digest" }
        }
    }
}

private fun matches(asset: WakeWordAsset, bytes: ByteArray): Boolean =
    bytes.size.toLong() == asset.byteSize && bytes.toByteString().sha256().hex() == asset.sha256.hex

private fun validateOrigin(origin: String): Url {
    require(origin.none(Char::isWhitespace))
    require(origin.substringAfter("://", "").substringBefore('/').isNotEmpty())
    val url = Url(origin)
    require(url.protocol == URLProtocol.HTTP || url.protocol == URLProtocol.HTTPS)
    require(url.host.isNotEmpty() && url.user == null && url.password == null)
    require(url.encodedQuery.isEmpty() && url.encodedFragment.isEmpty())
    require(url.encodedPath.isEmpty() || url.encodedPath == "/")
    return url
}
