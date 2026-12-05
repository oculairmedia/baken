package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.wake.assets.AssetProgress
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import com.letta.mobile.data.voice.wake.assets.WakeAssetFailure
import com.letta.mobile.data.voice.wake.assets.WakeAssetHandle
import com.letta.mobile.data.voice.wake.assets.WakeAssetId
import com.letta.mobile.data.voice.wake.assets.WakeWordAsset
import com.letta.mobile.data.voice.wake.assets.WakeWordAssetState
import com.letta.mobile.data.voice.wake.assets.WakeWordAssets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path
import kotlin.io.encoding.Base64

/**
 * Wake models provisioned from the host (`voice.v2.wake.asset`, streamed): the bytes of a model the
 * host's catalog lists, fetched only after [isEnabled] (the person's opt-in) and only for assets
 * the caller [allowed] (the shared front end and the catalog entries the host assigned), each written to
 * a temporary name, checked against its pinned size and SHA-256, and renamed atomically into [directory]
 * ([directory] must be this app's own; [remove] deletes it recursively). Nothing unverified is ever handed
 * to an engine, and a cached model that no longer matches its pin is fetched again.
 *
 * The host's model id for an asset is its file name without `.onnx`.
 */
class HostWakeAssets(
    private val link: HostVoiceLink,
    private val fileSystem: FileSystem,
    private val directory: Path,
    private val isEnabled: () -> Boolean,
    private val allowed: () -> List<WakeWordAsset>,
) : WakeWordAssets {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<WakeWordAssetState>(WakeWordAssetState.Missing)

    override val state: StateFlow<WakeWordAssetState> = mutableState

    override suspend fun ensure(required: List<WakeWordAsset>): WakeWordAssetState = mutex.withLock {
        if (!isEnabled()) return@withLock fail(WakeAssetFailure.NOT_ENABLED)
        val whitelist = allowed().associateBy { it.id }
        if (required.any { whitelist[it.id] != it }) return@withLock fail(WakeAssetFailure.NOT_WHITELISTED)
        val handles = mutableMapOf<WakeAssetId, WakeAssetHandle>()
        val wanted = required.distinctBy { it.id }
        for ((index, asset) in wanted.withIndex()) {
            if (!isEnabled()) return@withLock fail(WakeAssetFailure.NOT_ENABLED)
            mutableState.value = WakeWordAssetState.Downloading(AssetProgress(index.toFloat() / wanted.size))
            ensureOne(asset)?.let { return@withLock fail(it) }
            handles[asset.id] = FileHandle(asset, fileSystem, directory / asset.id.value)
        }
        WakeWordAssetState.Ready(ReadyWakeWordAssets(handles)).also { mutableState.value = it }
    }

    private suspend fun ensureOne(asset: WakeWordAsset): WakeAssetFailure? {
        val destination = directory / asset.id.value
        val cached = runCatching {
            fileSystem.createDirectories(directory)
            fileSystem.exists(destination) && matches(asset, fileSystem.read(destination) { readByteArray() })
        }.getOrElse { return WakeAssetFailure.STORAGE_FAILED }
        if (cached) return null
        val bytes = try {
            fetch(asset)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return WakeAssetFailure.DOWNLOAD_FAILED
        }
        return if (!matches(asset, bytes)) WakeAssetFailure.DIGEST_MISMATCH else store(asset, destination, bytes)
    }

    /** The model's bytes, frame by frame, gap-free and never more than its pinned size. */
    private suspend fun fetch(asset: WakeWordAsset): ByteArray {
        val limit = asset.byteSize.toInt()
        val out = ByteArray(limit)
        var length = 0
        var next = 0
        var summary: JsonObject? = null
        val params = buildJsonObject { put("model_id", asset.id.value.removeSuffix(MODEL_SUFFIX)) }
        link.stream(WAKE_ASSET, params).collect { frame ->
            when (frame.text("type")) {
                STREAM_FRAME -> {
                    check(frame.text("seq")?.toIntOrNull() == next++ && frame.text("offset")?.toLongOrNull() == length.toLong())
                    val piece = Base64.decode(frame.text("bytes").orEmpty())
                    check(length + piece.size <= limit)
                    piece.copyInto(out, length)
                    length += piece.size
                }
                RESPONSE -> {
                    check(frame.text("success") == "true")
                    summary = frame["result"] as? JsonObject
                }
            }
        }
        check(summary != null && length == limit)
        return out
    }

    private fun store(asset: WakeWordAsset, destination: Path, bytes: ByteArray): WakeAssetFailure? {
        if (!isEnabled()) return WakeAssetFailure.NOT_ENABLED
        val temporary = directory / (asset.id.value + ".tmp")
        return try {
            fileSystem.write(temporary) { write(bytes) }
            fileSystem.atomicMove(temporary, destination)
            null
        } catch (_: Exception) {
            WakeAssetFailure.STORAGE_FAILED
        } finally {
            runCatching { fileSystem.delete(temporary) }
        }
    }

    override suspend fun remove() = mutex.withLock {
        if (fileSystem.exists(directory)) fileSystem.deleteRecursively(directory)
        mutableState.value = WakeWordAssetState.Missing
    }

    private fun fail(reason: WakeAssetFailure): WakeWordAssetState = WakeWordAssetState.Failed(reason).also { mutableState.value = it }

    private class FileHandle(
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

    private companion object {
        const val WAKE_ASSET = "voice.v2.wake.asset"
        const val STREAM_FRAME = "admin_rpc_stream"
        const val RESPONSE = "admin_rpc_response"
        const val MODEL_SUFFIX = ".onnx"

        fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        fun matches(asset: WakeWordAsset, bytes: ByteArray): Boolean =
            bytes.size.toLong() == asset.byteSize && bytes.toByteString().sha256().hex() == asset.sha256.hex
    }
}
