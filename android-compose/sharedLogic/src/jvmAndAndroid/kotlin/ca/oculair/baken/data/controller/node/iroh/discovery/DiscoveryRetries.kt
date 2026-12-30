package ca.oculair.baken.data.controller.node.iroh.discovery

import java.io.File
import kotlin.time.TimeSource

private typealias RetryId = String

internal typealias DiscoveryClock = () -> Long

internal fun monotonicDiscoveryClock(): DiscoveryClock {
    val started = TimeSource.Monotonic.markNow()
    return { started.elapsedNow().inWholeMilliseconds }
}

internal class DiscoveryRetries(private val clock: DiscoveryClock) {
    data class FolderVersion(val folderMtime: Long, val recordMtime: Long)

    private data class Retry(val due: Long, val pause: Long, val version: FolderVersion)

    private var folders: Map<String, File> = emptyMap()
    private val retries = mutableMapOf<String, Retry>()

    fun refresh(candidates: Map<String, File>) {
        folders = candidates
        retries.keys.retainAll(candidates.keys)
    }

    fun clear() = refresh(emptyMap())

    fun forgetKnown(isKnown: (String) -> Boolean) {
        retries.keys.removeAll(isKnown)
    }

    operator fun contains(id: RetryId): Boolean = id in retries

    fun remove(id: RetryId) {
        retries.remove(id)
    }

    fun next(now: Long): String? = retries.keys.firstOrNull { canRetry(it, now) }

    fun begin(id: RetryId, now: Long): Boolean {
        if (!canRetry(id, now)) return false
        val retry = retries.getValue(id)
        retries.remove(id)
        retries[id] = retry
        return true
    }

    private fun canRetry(id: RetryId, now: Long): Boolean = retries[id]?.let {
        now >= it.due || folderVersion(id) != it.version
    } == true

    fun folderVersion(id: RetryId): FolderVersion {
        val folder = folders.getValue(id)
        return FolderVersion(folder.lastModified(), File(folder, "conversation.json").lastModified())
    }

    fun defer(id: RetryId, version: FolderVersion): Long {
        val previous = retries[id]?.takeIf { it.version == version }?.pause
        val pause = previous?.let { minOf(it * 2, MAX_RETRY_MS) } ?: INITIAL_RETRY_MS
        retries[id] = Retry(clock() + pause, pause, version)
        return pause
    }

    private companion object {
        const val INITIAL_RETRY_MS = 60_000L
        const val MAX_RETRY_MS = 3_600_000L
    }
}
