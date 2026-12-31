package ca.oculair.baken.data.pairing.journey.device

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

/** Hash a completed download before publishing it. */
fun File.sha256(): String {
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

/** Refuse an empty download, or one that differs from [expectedSha256] when the catalog names it. */
fun File.verifyModel(expectedSha256: String?) {
    check(length() > 0L) { "Downloaded model file is empty." }
    if (expectedSha256.isNullOrBlank()) return
    check(sha256().equals(expectedSha256, ignoreCase = true)) { "Downloaded checksum did not match the catalog metadata." }
}

/** Remove abandoned catalog transfers before the first download. */
fun cleanPartialModels(directory: File, names: Set<String>) {
    directory.listFiles()?.forEach { file ->
        val base = file.name.removeSuffix(".tmp")
        val partial = file.extension == "tmp" && base.substringAfterLast('.').toLongOrNull() != null
        if (partial && base.substringBeforeLast('.') in names) {
            file.delete()
        }
    }
}

/** Copy one transfer and check permission at each progress interval. */
suspend fun copyModelFile(input: InputStream, target: File, progress: (Long) -> Unit) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var downloaded = 0L
    var nextCheck = 0L
    target.outputStream().use { output ->
        while (true) {
            currentCoroutineContext().ensureActive()
            if (downloaded >= nextCheck) {
                progress(downloaded)
                nextCheck = downloaded + MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES
            }
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            downloaded += read
        }
    }
    progress(downloaded)
}

/** Throttle progress without hiding completion. */
fun shouldPublishEmbeddedModelProgress(
    previousBytesDownloaded: Long?,
    bytesDownloaded: Long,
    totalBytes: Long?,
): Boolean {
    val minDelta = totalBytes?.takeIf { it > 0L }?.let {
        (it / EMBEDDED_MODEL_PROGRESS_UPDATE_STEPS).coerceAtLeast(MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES)
    } ?: MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES
    if (previousBytesDownloaded == null) return true
    val complete = bytesDownloaded >= (totalBytes ?: Long.MAX_VALUE)
    return complete || bytesDownloaded - previousBytesDownloaded >= minDelta
}

/** Limit errors shown in the download screen. */
fun sanitizeEmbeddedModelDownloadFailure(message: String?): String {
    val firstLine = message
        ?.lineSequence()
        ?.firstOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: return "Download failed."
    val lower = firstLine.lowercase()
    if (OUT_OF_MEMORY.any { it in lower }) {
        return "Download failed because the app ran out of memory. Please retry after closing other apps."
    }
    return firstLine.take(MAX_EMBEDDED_MODEL_FAILURE_MESSAGE_CHARS)
}

private const val MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES = 1L * 1024L * 1024L
private const val EMBEDDED_MODEL_PROGRESS_UPDATE_STEPS = 100L
private const val MAX_EMBEDDED_MODEL_FAILURE_MESSAGE_CHARS = 160
private val OUT_OF_MEMORY = listOf("outofmemory", "out of memory", "failed to allocate")

/** Serialize even a rapid cancel, restart, cancel sequence through the same lock. */
class ModelTransfer(private val scope: CoroutineScope) {
    private val serial = Mutex()
    private var running: Job? = null
    private var restricted = false

    /** Join an active request or start its replacement. */
    @Synchronized
    fun start(wifi: Boolean, block: suspend () -> Unit): Job {
        running?.takeIf { it.isActive }?.let {
            if (wifi || !restricted) return it
            it.cancel()
        }
        restricted = wifi
        return scope.launch { serial.withLock { block() } }.also { running = it }
    }

    /** Stop the current request. */
    @Synchronized
    fun cancel() {
        running?.cancel()
    }

    /** Commit a verified file atomically with respect to cancellation. */
    @Synchronized
    fun publish(job: Job, block: () -> Unit) {
        job.ensureActive()
        block()
    }
}
