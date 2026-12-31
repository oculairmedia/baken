package ca.oculair.baken.runtime.local.modelcatalog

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

internal const val MIN_EMBEDDED_MODEL_PROGRESS_UPDATE_BYTES = 1L * 1024L * 1024L
private const val EMBEDDED_MODEL_PROGRESS_UPDATE_STEPS = 100L
private const val MAX_EMBEDDED_MODEL_FAILURE_MESSAGE_CHARS = 160
