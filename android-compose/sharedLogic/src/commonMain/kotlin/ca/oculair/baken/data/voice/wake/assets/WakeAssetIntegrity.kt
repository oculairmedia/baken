package ca.oculair.baken.data.voice.wake.assets

import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path

/** Checks that downloaded or cached bytes still match their model pin. */
internal fun WakeWordAsset.matchesPinnedBytes(bytes: ByteArray): Boolean =
    bytes.size.toLong() == byteSize && bytes.toByteString().sha256().hex() == sha256.hex

/** Reads an asset from storage only while its recorded size still matches its pin. */
internal class FileWakeAssetHandle(
    override val asset: WakeWordAsset,
    private val fileSystem: FileSystem,
    private val path: Path,
) : WakeAssetHandle {
    override suspend fun bytes(): ByteArray {
        check(fileSystem.metadata(path).size == asset.byteSize) { "Wake asset no longer matches its pinned size" }
        return fileSystem.read(path) { readByteArray() }.also {
            check(asset.matchesPinnedBytes(it)) { "Wake asset no longer matches its pinned digest" }
        }
    }
}
