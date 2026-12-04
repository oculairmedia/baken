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
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path

/**
 * Fetches the host catalog and downloads its pinned openWakeWord models only after [isEnabled].
 * Model pins are host-provided; use a trusted origin because a host controls both models and pins.
 * [directory] must be an exclusive app-private directory; [remove] deletes it recursively.
 * The supplied filesystem must support atomic rename.
 * Requests do not follow redirects; the caller owns the HTTP engine and must call [close].
 */
class OpenWakeWordAssets(
    origin: String,
    engine: HttpClientEngine,
    private val fileSystem: FileSystem,
    private val directory: Path,
    private val isEnabled: () -> Boolean,
) : WakeWordAssets {
    private val base = validateOrigin(origin)
    private val client = HttpClient(engine) { expectSuccess = false; followRedirects = false }
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<WakeWordAssetState>(WakeWordAssetState.Missing)
    private val mutableCatalog = MutableStateFlow<OpenWakeWordCatalog?>(null)

    /** Most recently fetched and validated host catalog; null until explicitly refreshed. */
    val catalog: StateFlow<OpenWakeWordCatalog?> = mutableCatalog

    /**
     * Fetches the current catalog after opt-in; clears a stale catalog on any failure. A malformed
     * catalog is reported as [WakeAssetFailure.DIGEST_MISMATCH] and is never made available.
     */
    suspend fun refreshCatalog(): OpenWakeWordCatalogResult = mutex.withLock {
        mutableCatalog.value = null
        mutableState.value = WakeWordAssetState.Missing
        if (!isEnabled()) return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.NOT_ENABLED)
        val document = try {
            download("catalog.json", MAX_CATALOG_BYTES + 1)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DOWNLOAD_FAILED)
        }
        val parsed = try {
            if (document.size > MAX_CATALOG_BYTES) null
            else OpenWakeWordCatalog.parse(document.decodeToString(throwOnInvalidSequence = true))
        } catch (_: IllegalArgumentException) {
            null
        } ?: return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DIGEST_MISMATCH)
        if (!isEnabled()) return@withLock OpenWakeWordCatalogResult.Failed(WakeAssetFailure.NOT_ENABLED)
        mutableCatalog.value = parsed
        OpenWakeWordCatalogResult.Ready(parsed)
    }

    private fun whitelist(): Map<WakeAssetId, WakeWordAsset> =
        (mutableCatalog.value?.entries.orEmpty().map { it.asset } +
            listOf(OpenWakeWordSharedModels.mel, OpenWakeWordSharedModels.embedding)).associateBy { it.id }

    override val state: StateFlow<WakeWordAssetState> = mutableState

    override suspend fun ensure(required: List<WakeWordAsset>): WakeWordAssetState = mutex.withLock {
        if (!isEnabled()) return@withLock fail(WakeAssetFailure.NOT_ENABLED)
        val allowed = whitelist()
        if (required.any { allowed[it.id] != it }) return@withLock fail(WakeAssetFailure.NOT_WHITELISTED)
        val handles = mutableMapOf<WakeAssetId, WakeAssetHandle>()
        for ((index, asset) in required.distinctBy { it.id }.withIndex()) {
            if (!isEnabled()) return@withLock fail(WakeAssetFailure.NOT_ENABLED)
            mutableState.value = WakeWordAssetState.Downloading(AssetProgress(index.toFloat() / required.size))
            val failure = ensureOne(asset)
            if (failure != null) return@withLock fail(failure)
            handles[asset.id] = FileWakeAssetHandle(asset, fileSystem, directory / asset.id.value)
        }
        WakeWordAssetState.Ready(ReadyWakeWordAssets(handles)).also { mutableState.value = it }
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
        return store(asset, destination, bytes)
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

    private fun store(asset: WakeWordAsset, destination: Path, bytes: ByteArray): WakeAssetFailure? {
        if (!isEnabled()) return WakeAssetFailure.NOT_ENABLED
        val temporary = directory / (asset.id.value + ".tmp")
        return try {
            fileSystem.write(temporary) { write(bytes) }
            if (!isEnabled()) {
                WakeAssetFailure.NOT_ENABLED
            } else {
                fileSystem.atomicMove(temporary, destination)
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
            val bytes = ByteArray(limit)
            var length = 0
            try {
                while (length < bytes.size) {
                    val count = channel.readAvailable(bytes, length, bytes.size - length)
                    if (count < 0) break
                    length += count
                }
            } finally {
                channel.cancel(null)
            }
            bytes.copyOf(length)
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
    val url = Url(origin)
    require(url.protocol == URLProtocol.HTTP || url.protocol == URLProtocol.HTTPS)
    require(url.host.isNotEmpty() && url.user == null && url.password == null)
    require(url.encodedQuery.isEmpty() && url.encodedFragment.isEmpty())
    require(url.encodedPath.isEmpty() || url.encodedPath == "/")
    return url
}
