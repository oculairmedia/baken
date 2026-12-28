package ca.oculair.baken.data.controller.node.iroh.discovery

import ca.oculair.baken.data.controller.node.listcache.HeldListCache
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private typealias DiscoveryMillis = Long
private typealias DiscoveryWarning = (String, Int, Boolean) -> Unit
private typealias DiscoveryRetrieve = suspend (String, Long) -> Boolean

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
    private val retryScope: () -> CoroutineScope? = { null },
    private val onRetryDeferred: (String, Long) -> Unit = { _, _ -> },
    private val clock: DiscoveryClock = monotonicDiscoveryClock(),
) {
    private val scanning = Mutex()
    private val known = mutableSetOf<String>()
    private val pending = ArrayDeque<String>()
    private val retries = DiscoveryRetries(clock)
    /** Ids on disk at the first successful directory read; null until that read. */
    private var baseline: Set<String>? = null
    private var lastScanAt: DiscoveryMillis? = null
    private var directoryMtime: Long? = null
    private var directoryReadAt: DiscoveryMillis? = null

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
        warn: DiscoveryWarning,
        retrieve: DiscoveryRetrieve,
    ) {
        if (!authenticated || !scanning.tryLock()) return
        val retry = try {
            pass(warn, retrieve)
        } finally {
            scanning.unlock()
        }
        if (retry != null) retryScope()?.launch { retryOne(retry, warn, retrieve) }
    }

    private suspend fun pass(warn: DiscoveryWarning, retrieve: DiscoveryRetrieve): String? {
        val now = clock()
        if (lastScanAt?.let { now - it < MIN_INTERVAL_MS } == true) return null
        lastScanAt = now
        refreshPending(now, warn)
        pending.removeAll { isKnown(it) }
        retries.forgetKnown(::isKnown)
        val retry = retries.next(now)
        primePending(now, retrieve)
        if (retryScope() != null) return retry
        if (retry != null) retryInline(retry, now, retrieve)
        return null
    }

    private suspend fun primePending(started: DiscoveryMillis, retrieve: DiscoveryRetrieve) {
        repeat(minOf(MAX_PER_PASS, pending.size)) {
            val budget = remainingBudget(started)
            if (budget <= Duration.ZERO) return
            primeFresh(pending.removeFirst(), budget, retrieve)
        }
    }

    private suspend fun retryInline(id: String, started: DiscoveryMillis, retrieve: DiscoveryRetrieve) {
        val budget = remainingBudget(started)
        if (budget <= Duration.ZERO || isKnown(id)) return
        if (!retries.begin(id, clock())) return
        primeOne(id, budget, retrieve)
    }

    private fun remainingBudget(started: DiscoveryMillis): Duration =
        minOf(PASS_BUDGET_MS - (clock() - started), RETRIEVE_BUDGET_MS).milliseconds

    private suspend fun primeFresh(id: String, budget: Duration, retrieve: DiscoveryRetrieve) {
        if (isKnown(id)) return
        try {
            primeOne(id, budget, retrieve)
        } catch (cancelled: CancellationException) {
            if (!isKnown(id)) pending.addFirst(id)
            throw cancelled
        }
    }

    private suspend fun retryOne(id: String, warn: DiscoveryWarning, retrieve: DiscoveryRetrieve) {
        if (!scanning.tryLock()) return
        try {
            if (!isKnown(id) && retries.begin(id, clock())) primeOne(id, BACKGROUND_RETRY_MS.milliseconds, retrieve)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            warn("conversation_discovery.retry_aborted", 1, false)
        } finally {
            scanning.unlock()
        }
    }

    private suspend fun primeOne(id: String, budget: Duration, retrieve: DiscoveryRetrieve) {
        val version = retries.folderVersion(id)
        val loaded = withTimeoutOrNull(budget) {
            retrieve(id, (budget.inWholeMilliseconds - RETRIEVE_GRACE_MS).coerceAtLeast(1L))
        } == true
        if (loaded) {
            retries.remove(id)
            recordPrimed(id)
        } else {
            onRetryDeferred(id, retries.defer(id, version))
        }
    }

    private suspend fun recordPrimed(id: String) = withContext(NonCancellable) {
        synchronized(known) { known.add(id) }
        heldList?.invalidate()
        if (baseline?.contains(id) != true) onPrimed(id, null)
    }

    private fun refreshPending(now: DiscoveryMillis, warn: DiscoveryWarning) {
        if (!directory.isDirectory) {
            directoryMtime = null
            directoryReadAt = null
            pending.clear()
            retries.clear()
            return
        }
        val modified = directory.lastModified()
        if (directoryMtime == modified && directoryReadAt?.let { now - it < FULL_RECHECK_MS } == true) return
        val candidates = readCandidates(warn) ?: return
        enqueueCandidates(candidates)
        directoryMtime = modified
        directoryReadAt = now
    }

    private fun enqueueCandidates(candidates: Map<String, File>) {
        val ids = candidates.keys
        retries.refresh(candidates)
        if (baseline == null) baseline = ids
        pending.retainAll(ids)
        val queued = pending.toSet()
        ids.sorted().filterNot { it in queued || it in retries || isKnown(it) }.forEach(pending::addLast)
    }

    private fun readCandidates(warn: DiscoveryWarning): Map<String, File>? {
        val names = directory.list() ?: run {
            warn("conversation_discovery.directory_unreadable", 0, false)
            return null
        }
        var malformed = 0
        val candidates = names.mapNotNull { name ->
            decodedOrNull(name, decodeId) { malformed++ }?.let { it to File(directory, name) }
        }.toMap()
        if (malformed > 0) {
            warn("conversation_discovery.invalid_names", malformed, false)
        }
        return candidates
    }

    private fun isKnown(id: String): Boolean = synchronized(known) { id in known }

    companion object {
        internal const val MAX_PER_PASS = 32
        internal const val MIN_INTERVAL_MS = 5_000L
        private const val PASS_BUDGET_MS = 1_500L
        private const val RETRIEVE_BUDGET_MS = 500L
        private const val BACKGROUND_RETRY_MS = 3_500L
        private const val RETRIEVE_GRACE_MS = 25L
        private const val FULL_RECHECK_MS = 60_000L
    }
}

private fun decodedOrNull(name: String, decodeId: (String) -> String?, onMalformed: () -> Unit): String? = try {
    decodeId(name)
} catch (_: IllegalArgumentException) {
    onMalformed()
    null
}
