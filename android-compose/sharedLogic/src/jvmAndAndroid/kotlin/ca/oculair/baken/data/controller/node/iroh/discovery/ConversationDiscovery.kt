package ca.oculair.baken.data.controller.node.iroh.discovery

import ca.oculair.baken.data.controller.node.listcache.HeldListCache
import ca.oculair.baken.data.storage.sha256Hex
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Primes records created by other local-backend processes before either kind of held list is served.
 * Every record is primed, but [onPrimed] hears only of ids that appeared after the first directory
 * read: what was already on disk when this host started (a wrapper restart) is not news to clients.
 */
internal class ConversationDiscovery(
    private val directory: File,
    val heldList: HeldListCache?,
    private val decodeId: (String) -> String?,
    private val onPrimed: suspend (String, String?) -> Unit = { _, _ -> },
    private val retryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val scanning = Mutex()
    private val known = mutableSetOf<String>()
    private val pending = ArrayDeque<String>()
    private val folders = mutableMapOf<String, File>()
    private val retries = mutableMapOf<String, Retry>()

    private data class Retry(val due: Long, val pause: Long, val modified: Pair<Long, Long>)
    /** Ids on disk at the first successful directory read; null until that read. */
    private var baseline: Set<String>? = null
    private var lastScanAt: Long? = null
    private var directoryMtime: Long? = null
    private var directoryReadAt: Long? = null

    /** Remember raw server rows, prior to the caller's output scope and page filters. */
    fun remember(rows: JsonArray) {
        val ids = rows.mapNotNull { (it as? JsonObject)?.get("id") as? JsonPrimitive }
            .mapNotNull { it.contentOrNull }
        synchronized(known) { known.addAll(ids) }
    }

    /**
     * Runs a bounded pass unless one ran within [MIN_INTERVAL_MS]. A call arriving while another
     * request's pass is retrieving returns at once rather than waiting for it: that pass announces
     * what it finds and drops the held list, so the caller's list is never held up by it.
     */
    suspend fun prime(
        authenticated: Boolean,
        warn: (String, Int, Boolean) -> Unit,
        retrieve: suspend (String, Long) -> Boolean,
    ) {
        if (!authenticated || !scanning.tryLock()) return
        val retry = try {
            pass(warn, retrieve)
        } finally {
            scanning.unlock()
        }
        if (retry != null) retryScope.launch { retryOne(retry, retrieve) }
    }

    private suspend fun pass(warn: (String, Int, Boolean) -> Unit, retrieve: suspend (String, Long) -> Boolean): String? {
        val now = clock()
        if (lastScanAt?.let { now - it < MIN_INTERVAL_MS } == true) return null
        lastScanAt = now
        refreshPending(now, warn)
        pending.removeAll { isKnown(it) }
        retries.keys.removeAll { isKnown(it) }
        val retry = retries.keys.firstOrNull { canRetry(it, now) }
        repeat(minOf(MAX_PER_PASS, pending.size)) {
            val remaining = PASS_BUDGET_MS - (clock() - now)
            if (remaining <= 0) return retry
            primeFresh(pending.removeFirst(), minOf(remaining, RETRIEVE_BUDGET_MS), retrieve)
        }
        return retry
    }

    private suspend fun primeFresh(id: String, budget: Long, retrieve: suspend (String, Long) -> Boolean) {
        if (isKnown(id)) return
        try {
            primeOne(id, budget, retrieve)
        } catch (cancelled: CancellationException) {
            if (!isKnown(id)) pending.addFirst(id)
            throw cancelled
        }
    }

    private suspend fun retryOne(id: String, retrieve: suspend (String, Long) -> Boolean) {
        if (!scanning.tryLock()) return
        try {
            if (!isKnown(id) && canRetry(id, clock())) primeOne(id, RETRIEVE_BUDGET_MS, retrieve)
        } finally {
            scanning.unlock()
        }
    }

    private fun canRetry(id: String, now: Long): Boolean = retries[id]?.let {
        now >= it.due || folderVersion(id) != it.modified
    } == true

    private suspend fun primeOne(id: String, budget: Long, retrieve: suspend (String, Long) -> Boolean) {
        val version = folderVersion(id)
        val loaded = withTimeoutOrNull(budget.milliseconds) {
            retrieve(id, (budget - RETRIEVE_GRACE_MS).coerceAtLeast(1L))
        } == true
        if (loaded) {
            retries.remove(id)
            recordPrimed(id)
        } else {
            deferRetry(id, version)
        }
    }

    private fun folderVersion(id: String): Pair<Long, Long> {
        val folder = folders.getValue(id)
        return folder.lastModified() to File(folder, "conversation.json").lastModified()
    }

    private fun deferRetry(id: String, version: Pair<Long, Long>) {
        val previous = retries[id]?.takeIf { it.modified == version }?.pause
        val pause = previous?.let { minOf(it * 2, MAX_RETRY_MS) } ?: INITIAL_RETRY_MS
        retries[id] = Retry(clock() + pause, pause, version)
        Telemetry.event(
            "IrohNode", "conversation_discovery.retrieve_failed",
            "idHash" attr sha256Hex(id.encodeToByteArray()).take(12), "pauseMs" attr pause,
            level = Telemetry.Level.WARN,
        )
    }

    private suspend fun recordPrimed(id: String) {
        synchronized(known) { known.add(id) }
        heldList?.invalidate()
        if (baseline?.contains(id) != true) onPrimed(id, null)
    }

    private fun refreshPending(now: Long, warn: (String, Int, Boolean) -> Unit) {
        if (!directory.isDirectory) {
            directoryMtime = null
            directoryReadAt = null
            pending.clear()
            retries.clear()
            folders.clear()
            return
        }
        val modified = directory.lastModified()
        if (directoryMtime == modified && directoryReadAt?.let { now - it < FULL_RECHECK_MS } == true) return
        val candidates = readCandidates(warn) ?: return
        val ids = candidates.keys
        folders.clear()
        folders.putAll(candidates)
        retries.keys.retainAll(ids)
        if (baseline == null) baseline = ids
        pending.retainAll(ids)
        val queued = pending.toSet()
        ids.sorted().filterNot { it in queued || it in retries || isKnown(it) }.forEach(pending::addLast)
        directoryMtime = modified
        directoryReadAt = now
    }

    private fun readCandidates(warn: (String, Int, Boolean) -> Unit): Map<String, File>? {
        val names = directory.list() ?: run {
            warn("conversation_discovery.directory_unreadable", 0, false)
            return null
        }
        var malformed = 0
        val candidates = names.mapNotNull { name ->
            conversationId(name) { malformed++ }?.let { it to File(directory, name) }
        }.toMap()
        if (malformed > 0) {
            warn("conversation_discovery.invalid_names", malformed, false)
        }
        return candidates
    }

    private fun isKnown(id: String): Boolean = synchronized(known) { id in known }

    private fun conversationId(name: String, onMalformed: () -> Unit): String? = try {
        decodeId(name)
    } catch (_: IllegalArgumentException) {
        onMalformed()
        null
    }

    companion object {
        internal const val MAX_PER_PASS = 32
        internal const val MIN_INTERVAL_MS = 5_000L
        private const val PASS_BUDGET_MS = 1_500L
        private const val RETRIEVE_BUDGET_MS = 500L
        private const val RETRIEVE_GRACE_MS = 25L
        private const val INITIAL_RETRY_MS = 60_000L
        private const val MAX_RETRY_MS = 3_600_000L
        private const val FULL_RECHECK_MS = 60_000L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
