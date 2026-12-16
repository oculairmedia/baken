package com.letta.mobile.data.timeline

import androidx.paging.PagingSource
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TimelineFence(val scope: TimelineScope, val generation: TimelineSelectionGeneration, val requestId: TimelineRequestId)

sealed interface TimelineOpenResult {
    data class Opened(val selection: TimelinePagingSelection) : TimelineOpenResult
    data object MissingTarget : TimelineOpenResult
    data class Unavailable(val reason: String) : TimelineOpenResult
}

/** Shared canonical writer. Hosts inject real bounded persistence and exact semantic evidence. */
class CanonicalTimelineEngine(
    private val store: TimelineBoundedStore,
    private val evidence: TimelineEvidencePort,
    private val enabled: Boolean = false,
    private val liveReducer: TimelineLiveReducer? = null,
) {
    private val mutex = Mutex()
    private var generation = 0L
    private var sequence = 0L
    private var request: TimelineFence? = null
    private var continuation: TimelineContinuation = TimelineContinuation.Initial
    private val mutableSelection = MutableStateFlow<TimelinePagingSelection?>(null)
    val selection = mutableSelection.asStateFlow()
    private val mutableLive = MutableStateFlow<TimelineLivePublication?>(null)
    val live = mutableLive.asStateFlow()
    private var liveRequest: TimelineFence? = null
    private val sources = mutableSetOf<PagingSource<TimelinePageKey, TimelineSettledRow>>()
    private val budget = TimelinePageBudget(64, 2L * 1024 * 1024)

    suspend fun open(scope: TimelineScope, around: TimelineMessageId? = null): TimelineOpenResult = mutex.withLock {
        if (!enabled) return@withLock TimelineOpenResult.Unavailable("Canonical timeline rollout disabled")
        val key = around?.let { store.locate(scope, it) ?: return@withLock TimelineOpenResult.MissingTarget }
        check(generation < Long.MAX_VALUE)
        val nextGeneration = TimelineSelectionGeneration(++generation)
        request = null
        liveRequest = null
        mutableLive.value = TimelineLivePublication(scope, nextGeneration, null)
        invalidate()
        val selected = TimelinePagingSelection(scope, nextGeneration, key) {
            TimelineLedgerPagingSource(scope, store, budget) { source ->
                mutex.withLock {
                    val current = mutableSelection.value?.generation == nextGeneration
                    if (current) sources.add(source) else source.invalidate()
                    current
                }
            }
        }
        mutableSelection.value = selected
        TimelineOpenResult.Opened(selected)
    }

    suspend fun beginRequest(selected: TimelinePagingSelection): TimelineFence = mutex.withLock {
        check(selected === mutableSelection.value) { "Stale selection" }
        check(sequence < Long.MAX_VALUE)
        TimelineFence(selected.scope, selected.generation, TimelineRequestId((++sequence).toString())).also { request = it }
    }

    suspend fun applyPage(fence: TimelineFence, page: TimelineRemotePageResult.Page): Boolean = mutex.withLock {
        if (request != fence || page.requestId != fence.requestId || page.selectionGeneration != fence.generation) return@withLock false
        require(page.records.size <= budget.maxMetadataRows && page.decodedBodyBytes in 0..budget.maxDecodedBodyBytes)
        require(!page.hasMore || page.nextContinuation != null)
        var changed = false
        store.transaction(fence.scope) {
            for (record in page.records) {
                when (val decision = evidence.merge(this, record)) {
                    is TimelineEvidenceDecision.Write -> { put(decision.record); changed = true }
                    is TimelineEvidenceDecision.Unavailable -> error(decision.reason)
                    TimelineEvidenceDecision.Unchanged -> Unit
                }
            }
            check(!page.hasMore || page.nextContinuation != continuation) { "Remote cursor made no progress" }
            cursor(page.nextContinuation, page.hasMore)
            if (changed) nextRevision()
        }
        continuation = page.nextContinuation ?: continuation
        request = null
        if (changed) invalidate()
        true
    }

    suspend fun beginLive(selected: TimelinePagingSelection): TimelineFence = mutex.withLock {
        check(selected === mutableSelection.value)
        check(sequence < Long.MAX_VALUE)
        TimelineFence(selected.scope, selected.generation, TimelineRequestId((++sequence).toString())).also { liveRequest = it }
    }

    suspend fun ingest(fence: TimelineFence, frame: com.letta.mobile.data.model.LettaMessage): Boolean = mutex.withLock {
        if (liveRequest != fence) return@withLock false
        val previous = mutableLive.value
        if (previous?.settlementRevision != null) return@withLock false
        val block = checkNotNull(liveReducer) { "Exact live reducer unavailable" }.reduce(previous?.block, frame)
        require(block.decodedBytes in 0..budget.maxDecodedBodyBytes)
        require(previous?.block?.terminal != true || block.terminal) { "Terminal precedence violated" }
        val revision = if (block.terminal) {
            val record = checkNotNull(block.settlement) { "Terminal lacks canonical settlement record" }
            store.transaction(fence.scope) {
                when (val decision = evidence.merge(this, record)) {
                    is TimelineEvidenceDecision.Write -> { put(decision.record); nextRevision() }
                    TimelineEvidenceDecision.Unchanged -> error("Settlement acknowledgment requires existing durable revision")
                    is TimelineEvidenceDecision.Unavailable -> error(decision.reason)
                }
            }
        } else null
        mutableLive.value = TimelineLivePublication(fence.scope, fence.generation, block, revision)
        if (revision != null) invalidate()
        true
    }

    suspend fun acknowledgeSettlement(selected: TimelinePagingSelection, row: TimelineSettledRow): Boolean = mutex.withLock {
        val publication = mutableLive.value ?: return@withLock false
        val revision = publication.settlementRevision ?: return@withLock false
        if (selected !== mutableSelection.value || row.id != publication.block?.identity || row.revision < revision) return@withLock false
        mutableLive.value = publication.copy(block = null, settlementRevision = null)
        liveRequest = null
        true
    }

    private fun invalidate() {
        sources.forEach { it.invalidate() }
        sources.clear()
    }
}
