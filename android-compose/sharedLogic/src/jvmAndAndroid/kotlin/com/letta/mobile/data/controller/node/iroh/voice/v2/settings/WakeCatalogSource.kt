package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.WakeCatalogEntry
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.WakeModelId
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

/** One read of a catalogued wake asset: [bytes] from the requested offset, and whether they end the file. */
internal class WakeAssetSlice(val bytes: ByteArray, val last: Boolean) {
    override fun toString(): String = "WakeAssetSlice(bytes=${bytes.size}, last=$last)"
}

/**
 * The wake catalog the host serves: which wake models exist and their bytes. Only entries that can be served
 * exactly as described (whitelisted file name, exact size and SHA-256) are listed; everything else is absent.
 */
internal interface WakeCatalogSource {
    /** The servable entries, in catalog order. */
    fun entries(): List<WakeCatalogEntry>

    /**
     * Up to [limit] bytes of [model]'s file from [offset], or null when [model] is not catalogued or
     * [offset] is outside the file.
     */
    fun slice(model: WakeModelId, offset: Long, limit: Int = HostVoiceV2Wire.MAX_ASSET_FRAME_BYTES): WakeAssetSlice?
}

/**
 * One entry of the host's `catalog.json`: the contract's [WakeCatalogEntry] fields plus the host-internal [file] (the
 * whitelisted name of the model file beside the catalog), which never goes on the wire.
 */
@Serializable
internal data class WakeCatalogFileEntry(
    @SerialName("model_id") val modelId: WakeModelId,
    @SerialName("label") val label: String,
    @SerialName("file") val file: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("sha256") val sha256: String,
    @SerialName("default_sensitivity") val defaultSensitivity: Float = DEFAULT_SENSITIVITY,
    @SerialName("licence") val licence: String = "",
    @SerialName("dev_only") val devOnly: Boolean = false,
) {
    /** The entry as the contract serves it. */
    fun toEntry(): WakeCatalogEntry = WakeCatalogEntry(modelId, label, sha256, sizeBytes, defaultSensitivity, licence, devOnly)

    private companion object {
        const val DEFAULT_SENSITIVITY = 0.5f
    }
}

/** The catalog file's shape: `{"entries":[...]}`. */
@Serializable
internal data class WakeCatalogFile(
    @SerialName("entries") val entries: List<WakeCatalogFileEntry> = emptyList(),
)

/**
 * The catalog read from a host directory: `catalog.json` beside the model files it names. An entry is served
 * only when its `file` is a plain name inside [directory] (no separators, not hidden), the file exists, its size
 * equals the catalog's and its SHA-256 equals the catalog's; the check is cached per file stamp (modified time
 * and size), so an edited or replaced file is checked again at once. An entry that fails is omitted and counted in
 * telemetry; a missing or malformed catalog serves no entries. Reads no network and writes nothing.
 */
internal class DirectoryWakeCatalog(private val directory: Path) : WakeCatalogSource {
    private val verified = java.util.concurrent.ConcurrentHashMap<String, Verified>()

    override fun entries(): List<WakeCatalogEntry> = servable().map { it.toEntry() }

    private fun servable(): List<WakeCatalogFileEntry> {
        val declared = declared()
        val servable = declared.filter { servable(it) }
        if (servable.size != declared.size) {
            Telemetry.event("VoiceHost", "wake_catalog.entries_omitted", "omitted" attr (declared.size - servable.size))
        }
        return servable
    }

    override fun slice(model: WakeModelId, offset: Long, limit: Int): WakeAssetSlice? {
        val entry = servable().firstOrNull { it.modelId == model } ?: return null
        if (offset < 0 || offset >= entry.sizeBytes) return null
        val count = minOf(limit.toLong(), entry.sizeBytes - offset).toInt()
        return try {
            RandomAccessFile(directory.resolve(entry.file).toFile(), "r").use { file ->
                file.seek(offset)
                val buffer = ByteArray(count)
                file.readFully(buffer)
                WakeAssetSlice(buffer, last = offset + count >= entry.sizeBytes)
            }
        } catch (expectedFailure: IOException) {
            null
        }
    }

    private fun declared(): List<WakeCatalogFileEntry> {
        val path = directory.resolve(CATALOG_FILE)
        val text = runCatching { if (Files.isRegularFile(path)) Files.readString(path) else null }.getOrNull() ?: return emptyList()
        val file = runCatching { LettaJson.persisted.decodeFromString(WakeCatalogFile.serializer(), text) }.getOrNull() ?: return emptyList()
        val seen = HashSet<WakeModelId>()
        return file.entries.filter { seen.add(it.modelId) }
    }

    private fun servable(entry: WakeCatalogFileEntry): Boolean {
        if (!plainName(entry.file) || !DIGEST.matches(entry.sha256) || entry.sizeBytes < 0) return false
        val path = directory.resolve(entry.file)
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) return false
        val stamp = runCatching { Stamp(Files.getLastModifiedTime(path).toMillis(), Files.size(path)) }.getOrNull() ?: return false
        if (stamp.size != entry.sizeBytes) return false
        val known = verified[entry.file]
        if (known != null && known.stamp == stamp) return known.digest == entry.sha256
        val digest = runCatching { sha256Of(path) }.getOrNull() ?: return false
        verified[entry.file] = Verified(stamp, digest)
        return digest == entry.sha256
    }

    private fun plainName(name: String): Boolean =
        name.isNotEmpty() && name.length <= MAX_NAME && !name.startsWith(".") && name != CATALOG_FILE &&
            name.none { it == '/' || it == '\\' || it.isISOControl() }

    private fun sha256Of(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private data class Stamp(val modified: Long, val size: Long)

    private class Verified(val stamp: Stamp, val digest: String)

    private companion object {
        const val CATALOG_FILE = "catalog.json"
        const val MAX_NAME = 128
        const val BUFFER = 64 * 1024
        val DIGEST = Regex("[0-9a-f]{64}")
    }
}

/** A catalog that serves nothing: a host without a wake catalog directory. */
internal object EmptyWakeCatalog : WakeCatalogSource {
    override fun entries(): List<WakeCatalogEntry> = emptyList()

    override fun slice(model: WakeModelId, offset: Long, limit: Int): WakeAssetSlice? = null
}
