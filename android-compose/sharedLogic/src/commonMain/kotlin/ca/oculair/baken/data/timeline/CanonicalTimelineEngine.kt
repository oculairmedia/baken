package ca.oculair.baken.data.timeline

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TimelineOpenTrace
import ca.oculair.baken.data.timeline.snapshot.TimelineSnapshotCodec
import ca.oculair.baken.data.timeline.snapshot.StoredTimelineEvent
import ca.oculair.baken.data.timeline.snapshot.toStoredTimelineEvent
import ca.oculair.baken.data.timeline.snapshot.toConfirmedTimelineEventWithImageBodies
import ca.oculair.baken.data.timeline.snapshot.TimelineImageBodyReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

/** A shared semantic writer, never implemented by the platform persistence backend. */
fun interface TimelineCanonicalWriter {
    /** Resolve exact evidence and write ledger/evidence atomically; return whether either changed. */
    suspend fun merge(transaction: TimelineStoreTransaction, record: TimelineRemoteRecord): Boolean
}

data class TimelineEngineSelection(
    val scope: TimelineScope,
    val generation: TimelineSelectionGeneration,
    val anchor: TimelinePageKey?,
)

data class TimelineEngineRequest(val selection: TimelineEngineSelection, val remote: TimelineRemotePageRequest)

data class TimelineEnginePublication(
    val selection: TimelineEngineSelection? = null,
    val durableRevision: Long = 0,
)

sealed interface TimelineEngineOpen {
    data class Opened(val selection: TimelineEngineSelection) : TimelineEngineOpen
    data object Disabled : TimelineEngineOpen
    data object MissingTarget : TimelineEngineOpen
}

enum class TimelineEnginePageOutcome { Applied, Stale, NoProgress }

data class TimelineEngineReconcileResult(val outcome: TimelineEnginePageOutcome, val appended: Int = 0, val committedSequence: Long? = null)

/**
 * Serialized shadow coordinator. The mutex covers suspending storage transactions, not just dispatch.
 * No host may enable this until an exact shared semantic writer and transport binding are supplied.
 */
class CanonicalTimelineEngine(
    private val store: TimelineBoundedStore,
    private val writer: TimelineCanonicalWriter,
    val budget: TimelinePageBudget = TimelinePageBudget(64, 2L * 1024 * 1024),
    private val enabled: Boolean = false,
) {
    private val mutex = Mutex()
    private var generation = 0L
    private var sequence = 0L
    private var pending: TimelineEngineRequest? = null
    private var pendingReconcile: TimelineEngineRequest? = null
    private val mutablePublication = MutableStateFlow(TimelineEnginePublication())
    val publication = mutablePublication.asStateFlow()
    private var liveFence: TimelineLiveFence? = null
    private var liveReduction: TimelineReducerState? = null
    private var liveReturns = emptySet<String>()
    private val mutableLive = MutableStateFlow<TimelineLivePublication?>(null)
    val live = mutableLive.asStateFlow()
    private val mutableSettling = MutableStateFlow<List<TimelineLivePublication>>(emptyList())
    val settling = mutableSettling.asStateFlow()

    suspend fun beginLive(selection: TimelineEngineSelection): TimelineLiveFence = mutex.withLock {
        check(selection === mutablePublication.value.selection) { "Stale selection" }
        // Keep the prior reply visible while its durable row is still waiting to become resident.
        check(sequence < Long.MAX_VALUE)
        TimelineLiveFence(selection, TimelineRequestId((++sequence).toString())).also {
            // A response fetched before this run cannot repair the post-run timeline.
            pendingReconcile = null
            mutableLive.value?.takeIf { previous -> previous.settlementRevision != null }?.let { previous ->
                mutableSettling.value = (mutableSettling.value + previous).takeLast(8)
            }
            liveFence = it
            liveReduction = TimelineReducerState(Timeline(conversationId = selection.scope.conversationId))
            liveReturns = emptySet()
            mutableLive.value = null
        }
    }

    suspend fun ingest(fence: TimelineLiveFence, frame: TimelineStreamFrame): Boolean = mutex.withLock {
        if (!ownsLive(fence) || mutableLive.value?.settlementRevision != null) return@withLock false
        val previous = checkNotNull(liveReduction)
        val next = when (frame) {
            is TimelineStreamFrame.Message -> previous.reduceLive(frame.message, fence.selection.scope.agentId)
            TimelineStreamFrame.Heartbeat -> return@withLock true
            TimelineStreamFrame.Done -> previous
            is TimelineStreamFrame.RawEvent -> error("Raw events must be decoded by the transport before ingest")
        }
        val events = next.timeline.events.filterIsInstance<TimelineEvent.Confirmed>()
        val nextReturns = liveReturns + listOfNotNull((frame as? TimelineStreamFrame.Message)?.message?.returnedCallId())
        // The overlay is a bounded resident view of a turn, not its record: a turn long enough to
        // exceed the budget is legal, and the durable rows still arrive through reconcile. Outgrowing
        // the budget therefore stops the overlay growing - it must never fail the turn, and it used
        // to kill the process mid-stream. A terminal frame adds no rows, so it can never be dropped.
        val overflow = overflowReason(events, nextReturns)
        if (overflow != null) {
            Telemetry.event(
                "CanonicalTimeline", "live.overlayFrameDropped",
                "reason" attr overflow, "rows" attr events.size,
            )
            return@withLock true
        }
        val terminal = frame == TimelineStreamFrame.Done
        // Sync/reconcile is the single durable writer; a stream-only identity would double the row.
        // Terminal frames only name the first revision that can carry this turn, so the overlay
        // knows when the settled ledger has caught up. Nothing here commits.
        val revision = if (terminal) store.read(fence.selection.scope) { checkpoint().revision + 1 } else null
        liveReduction = next
        liveReturns = nextReturns
        mutableLive.value = TimelineLivePublication(fence, TimelineLiveBlock(emptyList(), terminal, events), revision)
        true
    }

    /**
     * Folds a settled turn's late tail into its overlay without reopening the turn.
     *
     * A transport can deliver a reply's last deltas after its terminal; dropping them left the
     * overlay short of the stored reply, so content adoption failed and the positional fallback
     * had to guess. The settlement revision and aliases are kept: this is the same turn, only now
     * complete. False when no settled overlay of [fence] is resident to take it.
     */
    suspend fun ingestSettledTail(fence: TimelineLiveFence, message: ca.oculair.baken.data.model.LettaMessage): Boolean =
        mutex.withLock { foldSettledTail(fence, message) }

    private fun foldSettledTail(fence: TimelineLiveFence, message: ca.oculair.baken.data.model.LettaMessage): Boolean {
        val current = settledOverlayOf(fence) ?: return false
        val previous = liveReduction ?: return false
        val next = previous.reduceLive(message, fence.selection.scope.agentId)
        val events = next.timeline.events.filterIsInstance<TimelineEvent.Confirmed>()
        val nextReturns = liveReturns + listOfNotNull(message.returnedCallId())
        if (overflowReason(events, nextReturns) != null) return true
        liveReduction = next
        liveReturns = nextReturns
        mutableLive.value = current.copy(block = current.block.copy(events = events))
        return true
    }

    /** The resident settled overlay of [fence] for the current selection, if there is one. */
    private fun settledOverlayOf(fence: TimelineLiveFence): TimelineLivePublication? =
        mutableLive.value?.takeIf {
            liveFence === fence && fence.selection === mutablePublication.value.selection &&
                it.fence === fence && it.settlementRevision != null
        }


    /** Names the budget a frame would outgrow, or null when the overlay can still carry it. */
    private fun overflowReason(events: List<TimelineEvent.Confirmed>, returns: Set<String>): String? {
        if (events.size > budget.maxMetadataRows) return "row budget"
        if (returns.size > budget.maxMetadataRows) return "return index budget"
        var liveBytes = 0L
        for (event in events) {
            liveBytes += TimelineSnapshotCodec.json.encodeToString(
                StoredTimelineEvent.serializer(), event.toStoredTimelineEvent(),
            ).encodeToByteArray().size
            if (liveBytes > budget.maxDecodedBodyBytes) return "byte budget"
        }
        return null
    }

    suspend fun publishLive(fence: TimelineLiveFence, block: TimelineLiveBlock): Boolean = mutex.withLock {
        if (!ownsLive(fence)) return@withLock false
        if (mutableLive.value?.block?.terminal == true) return@withLock false
        validate(TimelineRemotePageResult.Page(
            fence.requestId, fence.selection.generation, block.records, null, false,
            block.records.sumOf { it.encodedBodyBytes },
        ), budget)
        val revision = if (block.terminal) store.transaction(fence.selection.scope) {
            val before = checkpoint()
            val changed = mergeRecords(block.records)
            currentCoroutineContext().ensureActive()
            if (changed) nextRevision() else before.revision
        } else null
        mutableLive.value = TimelineLivePublication(fence, block, revision)
        if (revision != null) mutablePublication.value = TimelineEnginePublication(fence.selection, revision)
        true
    }

    /** Runtime-only release when no viewport is attached; never discard a still-streaming block. */
    internal suspend fun releaseUnobservedSettlement(fence: TimelineLiveFence): Boolean = mutex.withLock {
        if (liveFence !== fence) return@withLock false
        if (fence.selection !== mutablePublication.value.selection) return@withLock false
        val current = mutableLive.value ?: return@withLock false
        if (current.settlementRevision == null) return@withLock false
        mutableLive.value = null
        liveFence = null
        liveReduction = null
        true
    }

    /** Host acknowledges only once the settled ledger it renders carries this turn's identity. */
    suspend fun acknowledgeSettlement(
        fence: TimelineLiveFence,
        presented: Map<TimelineMessageId, Long>,
    ): Boolean = mutex.withLock {
        val previous = mutableSettling.value.firstOrNull { it.fence === fence }
        if (previous != null) {
            val aliases = resolveAliases(fence.selection.scope, previous, presented)
            val updated = previous.copy(aliases = previous.aliases + aliases)
            mutableSettling.value = mutableSettling.value.mapNotNull {
                if (it.fence !== fence) it else updated.takeUnless { publication -> publication.isSettled(presented) }
            }
            return@withLock updated.isSettled(presented)
        }
        val current = mutableLive.value ?: return@withLock false
        if (current.fence !== fence) return@withLock false
        val nextAliases = resolveAliases(fence.selection.scope, current, presented)
        val active = if (nextAliases.isEmpty()) current
        else current.copy(aliases = current.aliases + nextAliases).also { mutableLive.value = it }
        if (!active.isSettled(presented)) return@withLock false
        mutableLive.value = null
        liveFence = null
        liveReduction = null
        true
    }

    /**
     * The one moment both names for a streamed reply are in hand.
     *
     * A streamed assistant message and its durable counterpart share no identifier: the stream
     * names it `cm-stream-*` with an otid derived from that same id, while the server names it and
     * derives its otid from its own. Neither side can find the other on its own, so the overlay
     * would sit on screen beside the settled row forever, showing the reply twice.
     *
     * This page is where the two meet. The live block holds the streamed events, the page holds the
     * records being committed for the very same turn, and pairing them here lets the overlay drain
     * against a row it could never have identified. Matching is by exact content within a single
     * settling turn, which is the narrowest join available - never across turns, and never on a
     * turn that is still streaming.
     */
    private fun adoptCommittedIdentities(committed: List<CommittedRow>) {
        val ordered = committed.sortedWith(compareBy({ it.orderDate }, { it.orderOtid }))
        mutableSettling.value = mutableSettling.value.map { publication ->
            publication.copy(aliases = publication.aliases + publication.adoptionsFrom(ordered))
        }
        val live = mutableLive.value ?: return
        if (live.settlementRevision == null) return
        val adopted = live.adoptionsFrom(ordered)
        if (adopted.isEmpty()) return
        mutableLive.value = live.copy(aliases = live.aliases + adopted)
    }

    /**
     * The sync writer's commit is the first moment alias evidence exists for this turn, so this
     * runs there rather than at the terminal frame: at Done the durable row has not been written
     * and there is nothing yet to resolve against.
     */
    private suspend fun attachResolvedAliases(scope: TimelineScope) {
        mutableSettling.value = mutableSettling.value.map { publication ->
            publication.copy(aliases = publication.aliases + resolveAliases(scope, publication, emptyMap()))
        }
        val live = mutableLive.value ?: return
        if (live.settlementRevision == null) return
        val aliases = resolveAliases(scope, live, emptyMap())
        if (aliases.isEmpty()) return
        mutableLive.value = live.copy(aliases = live.aliases + aliases)
    }

    private suspend fun resolveAliases(
        scope: TimelineScope,
        publication: TimelineLivePublication,
        presented: Map<TimelineMessageId, Long>,
    ): Map<String, TimelineMessageId> {
        // Alias evidence requires the exact canonical writer. Fallback writers without exact
        // canonical indexing rely on matching event identities directly or the strand guard.
        val exact = writer as? TimelineExactCanonicalWriter ?: return emptyMap()
        // An alias never changes once recorded, so a known one is never re-read. Events already
        // resident under their own id need no alias at all.
        val missing = publication.block.events.filter { event ->
            event.serverId !in publication.aliases && TimelineMessageId(event.serverId) !in presented
        }
        if (missing.isEmpty()) return emptyMap()
        val aliases = mutableMapOf<String, TimelineMessageId>()
        store.read(scope) {
            for (event in missing) {
                val canonical = exact.canonicalIdentity(this, event.serverId, event.otid)
                if (canonical.value != event.serverId) {
                    aliases[event.serverId] = canonical
                }
            }
        }
        return aliases
    }

    suspend fun open(scope: TimelineScope, target: TimelineMessageId? = null): TimelineEngineOpen = mutex.withLock {
        if (!enabled) return@withLock TimelineEngineOpen.Disabled
        val (checkpoint, anchor) = store.read(scope) { checkpoint() to target?.let { locate(it) } }
        if (target != null && anchor == null) return@withLock TimelineEngineOpen.MissingTarget
        check(generation < Long.MAX_VALUE)
        val selection = TimelineEngineSelection(scope, TimelineSelectionGeneration(++generation), anchor)
        pending = null
        liveFence = null
        liveReduction = null
        mutableLive.value = null
        mutableSettling.value = emptyList()
        mutablePublication.value = TimelineEnginePublication(selection, checkpoint.revision)
        TimelineEngineOpen.Opened(selection)
    }

    suspend fun hasOlderHistory(selection: TimelineEngineSelection): Boolean = mutex.withLock {
        check(selection === mutablePublication.value.selection) { "Stale selection" }
        store.read(selection.scope) { checkpoint().hasMore }
    }

    suspend fun beginPage(selection: TimelineEngineSelection): TimelineEngineRequest = mutex.withLock {
        check(selection === mutablePublication.value.selection) { "Stale selection" }
        val checkpoint = store.read(selection.scope) { checkpoint() }
        check(checkpoint.hasMore) { "History exhausted" }
        check(sequence < Long.MAX_VALUE)
        val remote = TimelineRemotePageRequest(
            selection.scope, TimelineRequestId((++sequence).toString()), selection.generation,
            TimelineRemoteOrder.NewestFirst, checkpoint.continuation ?: TimelineContinuation.Initial, budget,
        )
        TimelineEngineRequest(selection, remote).also { pending = it }
    }

    suspend fun applyPage(request: TimelineEngineRequest, page: TimelineRemotePageResult.Page): TimelineEnginePageOutcome =
        mutex.withLock {
            if (!accepts(pending, request, page)) return@withLock TimelineEnginePageOutcome.Stale
            validate(page, request.remote.budget)
            // Refuse an unadvanced cursor even for empty pages; never persist false exhaustion.
            if (page.hasMore && page.nextContinuation == request.remote.continuation) {
                pending = null
                return@withLock TimelineEnginePageOutcome.NoProgress
            }
            val revision = commitHistoryPage(request, page)
            // No suspension after commit: cancellation cannot strand the in-memory watermark.
            mutablePublication.value = TimelineEnginePublication(request.selection, revision)
            pending = null
            TimelineEnginePageOutcome.Applied
        }

    private suspend fun commitHistoryPage(request: TimelineEngineRequest, page: TimelineRemotePageResult.Page): Long {
        return store.transaction(request.selection.scope) {
            val before = checkpoint()
            check((before.continuation ?: TimelineContinuation.Initial) == request.remote.continuation) {
                "Durable cursor changed during request"
            }
            val changed = mergeRecords(page.records)
            val cursorChanged = before.continuation != page.nextContinuation || before.hasMore != page.hasMore
            if (cursorChanged) cursor(page.nextContinuation, page.hasMore)
            currentCoroutineContext().ensureActive()
            if (changed || cursorChanged) nextRevision() else before.revision
        }
    }

    internal var recentBudget = budget

    suspend fun beginReconcile(selection: TimelineEngineSelection): TimelineEngineRequest = mutex.withLock {
        check(selection === mutablePublication.value.selection) { "Stale selection" }
        check(sequence < Long.MAX_VALUE)
        val remote = TimelineRemotePageRequest(selection.scope, TimelineRequestId((++sequence).toString()),
            selection.generation, TimelineRemoteOrder.NewestFirst, TimelineContinuation.Initial, recentBudget)
        TimelineEngineRequest(selection, remote).also { pendingReconcile = it }
    }

    /** Recent-tail repair must not advance or exhaust the independent older-history cursor. */
    suspend fun reconcilePage(
        request: TimelineEngineRequest,
        page: TimelineRemotePageResult.Page,
    ): TimelineEnginePageOutcome = reconcilePageDetailed(request, page).outcome

    suspend fun reconcilePageDetailed(request: TimelineEngineRequest, page: TimelineRemotePageResult.Page): TimelineEngineReconcileResult =
        reconcilePageDetailed(request, page, catchUp = false)

    /** A viewport's bounded history read remains authoritative when its live terminal was missed. */
    internal suspend fun reconcilePageDetailed(
        request: TimelineEngineRequest,
        page: TimelineRemotePageResult.Page,
        catchUp: Boolean,
    ): TimelineEngineReconcileResult = mutex.withLock {
        if (!accepts(pendingReconcile, request, page)) {
            return@withLock TimelineEngineReconcileResult(TimelineEnginePageOutcome.Stale)
        }
        if (shouldDeferLiveReconcile(catchUp)) {
            return@withLock TimelineEngineReconcileResult(TimelineEnginePageOutcome.NoProgress)
        }
        validate(page, request.remote.budget)
        val committed = mutableListOf<CommittedRow>()
        val (revision, appended) = reconcileRecords(request, page, committed)
        mutablePublication.value = TimelineEnginePublication(request.selection, revision)
        adoptCommittedIdentities(committed)
        attachResolvedAliases(request.selection.scope)
        pendingReconcile = null
        TimelineEngineReconcileResult(TimelineEnginePageOutcome.Applied, appended,
            page.records.mapNotNull { it.message.seqId?.toLong() }.maxOrNull())
    }

    private suspend fun reconcileRecords(
        request: TimelineEngineRequest,
        page: TimelineRemotePageResult.Page,
        committed: MutableList<CommittedRow>,
    ): Pair<Long, Int> {
        return store.transaction(request.selection.scope) {
            var changed = false
            var appended = 0
            val exact = writer as? TimelineExactCanonicalWriter
            for (record in page.records) {
                currentCoroutineContext().ensureActive()
                val event = record.message.toTimelineEvent(0.0)
                val identity = canonicalRecordIdentity(record, event, exact)
                val existed = locate(identity) != null
                val merged = writer.merge(this, record)
                if (merged) {
                    changed = true
                    if (!existed) appended++
                }
                // Tool group ownership is known only after the merge.
                if (exact != null && event != null) {
                    committed += CommittedRow(
                        event, exact.canonicalEventIdentity(this, event), !existed,
                        record.message.date.orEmpty(), record.message.otid ?: record.message.id,
                    )
                }
            }
            currentCoroutineContext().ensureActive()
            finishReconcile(page, changed) to appended
        }
    }

    private suspend fun TimelineStoreTransaction.finishReconcile(page: TimelineRemotePageResult.Page, changed: Boolean): Long {
        // Only the first remote tail seeds the older cursor. Later catch-ups must not rewind it.
        if (recentBudget != budget && checkpoint().continuation == TimelineContinuation.Initial) {
            cursor(page.nextContinuation, page.hasMore)
            return nextRevision()
        }
        return if (changed) nextRevision() else checkpoint().revision
    }

    private suspend fun TimelineStoreReader.canonicalRecordIdentity(
        record: TimelineRemoteRecord,
        event: TimelineEvent.Confirmed?,
        exact: TimelineExactCanonicalWriter?,
    ): TimelineMessageId {
        if (exact == null || event == null) return record.identity
        return exact.canonicalIdentity(this, event.serverId, event.otid)
    }

    private fun shouldDeferLiveReconcile(catchUp: Boolean): Boolean {
        if (catchUp || mutableSettling.value.isNotEmpty()) return false
        return liveFence != null && mutableLive.value?.settlementRevision == null
    }

    /**
     * Presentation checks explicit suppression without erasing an in-flight page merely
     * because pending-send metadata advanced the checkpoint. Paging owns generation replacement.
     */
    suspend fun isSuppressed(
        selection: TimelineEngineSelection,
        identity: TimelineMessageId,
        revision: Long,
        event: TimelineEvent.Confirmed,
    ): Boolean = mutex.withLock {
        if (selection !== mutablePublication.value.selection) return@withLock true
        store.read(selection.scope) { isSuppressed(identity, revision, event) }
    }

    /**
     * Builds one bounded settled page while holding both the engine generation fence and one storage
     * snapshot. Presentation and its suppression evidence cannot be split by a concurrent writer.
     */
    suspend fun preparePage(
        selection: TimelineEngineSelection,
        position: TimelineReadPosition,
        maxRows: Int,
        ownAgentId: String?,
        adapter: TimelineSettledProjectionAdapter = DefaultTimelineSettledProjectionAdapter,
    ): TimelinePreparedPage = mutex.withPageSnapshotTiming {
        check(selection === mutablePublication.value.selection) { "Stale selection" }
        require(maxRows > 0)
        store.read(selection.scope) {
            val page = TimelineBoundedReader(store).run {
                preview(position, budget.copy(maxMetadataRows = minOf(maxRows, budget.maxMetadataRows)))
            }
            // Separate decoded-image budget; metadata and adjacent run context never resolve blobs.
            var imageBytesRemaining = 16L * 1024 * 1024
            val imageReader = this as? TimelineImageBodyReader
            val boundedImages = object : TimelineImageBodyReader {
                override suspend fun resolveImage(reference: ca.oculair.baken.data.timeline.snapshot.StoredImageBodyReference): String? {
                    if (reference.decodedBytes !in 1..imageBytesRemaining) return null
                    imageBytesRemaining -= reference.decodedBytes
                    return imageReader?.resolveImage(reference)
                }
            }
            val records = page.metadata.rows.zip(page.bodies) { metadata, body ->
                TimelineSettledRecord(metadata.key, metadata.contentType, body, page.metadata.revision, metadata.body)
            }.map { record ->
                val event = if (record.contentType == TIMELINE_EVENT_CONTENT_TYPE && !record.isPreview) {
                    val decoded = adapter.decode(record)
                    if (decoded.attachments.any { it.base64.isEmpty() }) {
                        val stored = TimelineSnapshotCodec.json.decodeFromString(
                            StoredTimelineEvent.serializer(), record.body.decodeToString(),
                        )
                        if (stored.attachments.any { it.bodyReference != null }) decoded.copy(
                            attachments = stored.toConfirmedTimelineEventWithImageBodies(boundedImages).attachments,
                        ) else decoded
                    } else decoded
                } else null
                projectionRecord(record, event) { isSuppressed(record.key.identity, record.revision, it) }
            }
            val remaining = minOf(budget.maxDecodedBodyBytes, TimelineBoundedReader.MAX_PAGE_BODY_BYTES) -
                page.bodies.sumOf { it.size.toLong() }
            val input = TimelinePageProjectionInput(
                TimelineProjectionContext(selection.scope, ownAgentId), records,
                runEnvelope(page.metadata, records, remaining, adapter),
            )
            input.preparedPage(page.metadata, adapter)
        }
    }

    private suspend fun TimelineStoreReader.isSuppressed(
        identity: TimelineMessageId,
        revision: Long,
        event: TimelineEvent.Confirmed,
    ): Boolean {
        require(revision <= checkpoint().revision) { "Future presentation revision" }
        val exact = writer as? TimelineExactCanonicalWriter ?: error("Exact writer required")
        val canonical = exact.canonicalIdentity(this, event.serverId, event.otid)
        require(identity == canonical) { "Suppression identity mismatch" }
        val bytes = evidence("suppression/server/${identity.value}", 64 * 1024)
        return event.messageType == TimelineMessageType.ASSISTANT && bytes != null &&
            TimelineSnapshotCodec.json.decodeFromString(AbandonedAssistantFragmentSuppression.serializer(), bytes.decodeToString()) ==
            event.toAbandonedAssistantFragmentSuppression()
    }

    /** Suppress exact abandoned tail fragments without deleting their raw durable bodies. */
    suspend fun suppressAbandonedTail(
        selection: TimelineEngineSelection,
        runId: String?,
        turnId: String?,
        reason: String,
        candidateRunIds: Set<String>,
    ): Int = mutex.withLock {
        check(selection === mutablePublication.value.selection) { "Stale selection" }
        check(liveFence == null || mutableLive.value?.settlementRevision != null) { "Turn still active" }
        val (revision, count) = store.transaction(selection.scope) {
            val timeline = readAssistantTail(selection.scope, budget)
            val result = timeline.cleanupAbandonedAssistantFragments(runId, turnId, reason, candidateRunIds)
            val changed = persistSuppressions(result.suppressions)
            (if (changed > 0) nextRevision() else checkpoint().revision) to changed
        }
        mutablePublication.value = TimelineEnginePublication(selection, revision)
        count
    }

    /**
     * A clean terminal supersedes the failure notices of earlier turns, as the
     * in-memory reducer's RetireTurnFailureNotices does. A notice is client-written and never
     * becomes a durable row, so it lives only in a settled overlay, which therefore never drained:
     * the notice stayed under every later reply. Retiring drops it from the settled overlays.
     */
    internal suspend fun retireTurnFailureNotices(selection: TimelineEngineSelection) = mutex.withLock {
        if (selection !== mutablePublication.value.selection) return@withLock
        mutableSettling.value = mutableSettling.value.map { it.withoutTurnFailureNotices() }
        mutableLive.value?.takeIf { it.settlementRevision != null }?.let { mutableLive.value = it.withoutTurnFailureNotices() }
    }

    /** [advance] false reads the generation turnStarted committed: no write, so no revision or redraw. */
    suspend fun advanceToolSweep(selection: TimelineEngineSelection, advance: Boolean = true): Long = mutex.withLock {
        check(selection === mutablePublication.value.selection)
        if (!advance) return@withLock store.read(selection.scope) { toolSweepGeneration() }
        val (sweepGeneration, revision) = store.transaction(selection.scope) {
            CanonicalToolIndex.advanceGeneration(this) to nextRevision()
        }
        mutablePublication.value = TimelineEnginePublication(selection, revision)
        sweepGeneration
    }

    suspend fun settleToolSweep(selection: TimelineEngineSelection, generation: Long): Int = mutex.withLock {
        check(selection === mutablePublication.value.selection)
        val (revision, count) = store.transaction(selection.scope) {
            if (toolSweepGeneration() != generation) return@transaction checkpoint().revision to 0
            val count = settleUnresolvedTools(generation, writer, budget)
            (if (count > 0) nextRevision() else checkpoint().revision) to count
        }
        mutablePublication.value = TimelineEnginePublication(selection, revision)
        count
    }

    suspend fun cancelPage(request: TimelineEngineRequest) = mutex.withLock {
        if (pending === request) pending = null
    }

    suspend fun cancelReconcile(request: TimelineEngineRequest) = mutex.withLock {
        if (pendingReconcile === request) pendingReconcile = null
    }

    suspend fun rejectReconcileNoProgress(
        request: TimelineEngineRequest,
        response: TimelineRemotePageResult.NoProgress,
    ): TimelineEnginePageOutcome = mutex.withLock {
        if (!accepts(pendingReconcile, request, response)) return@withLock TimelineEnginePageOutcome.Stale
        require(response.continuation == request.remote.continuation)
        pendingReconcile = null
        TimelineEnginePageOutcome.NoProgress
    }

    suspend fun rejectNoProgress(
        request: TimelineEngineRequest,
        response: TimelineRemotePageResult.NoProgress,
    ): TimelineEnginePageOutcome = mutex.withLock {
        if (!accepts(pending, request, response)) return@withLock TimelineEnginePageOutcome.Stale
        require(response.continuation == request.remote.continuation)
        pending = null
        TimelineEnginePageOutcome.NoProgress
    }

    suspend fun load(selection: TimelineEngineSelection, position: TimelineReadPosition, maxRows: Int): TimelineBodyPage =
        mutex.withLock {
            check(selection === mutablePublication.value.selection) { "Stale selection" }
            require(maxRows > 0)
            TimelineBoundedReader(store).preview(
                selection.scope, position, budget.copy(maxMetadataRows = minOf(maxRows, budget.maxMetadataRows))
            )
        }

    /** Chunk access shares the selection fence; a reference cannot cross conversation ownership. */
    suspend fun resolveBodyChunk(
        selection: TimelineEngineSelection,
        reference: TimelineBodyReference,
        offset: Long,
        maxBytes: Int,
    ): TimelineBodyChunk = mutex.withLock {
        check(selection === mutablePublication.value.selection) { "Stale selection" }
        require(reference.scope == selection.scope) { "Body scope mismatch" }
        TimelineBoundedReader(store).readChunk(reference, offset, maxBytes)
    }

    /** Resolve only the selected row, in one storage snapshot, without following a stale pointer. */
    suspend fun resolveBody(selection: TimelineEngineSelection, record: TimelineSettledRecord): TimelineSettledRecord =
        mutex.withLock {
            check(selection === mutablePublication.value.selection) { "Stale selection" }
            val pointer = record.pointer ?: return@withLock record
            if (!record.isPreview) return@withLock record
            require(pointer.encodedBytes <= budget.maxDecodedBodyBytes && pointer.encodedBytes <= Int.MAX_VALUE) {
                "Body requires chunked presentation"
            }
            store.read(selection.scope) {
                val page = metadata(TimelineReadPosition.Around(record.key), 1)
                check(page.revision == record.revision) { "Stale body revision" }
                val row = page.rows.singleOrNull { it.key == record.key }
                check(row?.body == pointer) { "Stale body pointer" }
                val bytes = ByteArray(pointer.encodedBytes.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    val requested = minOf(64 * 1024, bytes.size - offset)
                    val chunk = body(pointer, offset.toLong(), requested)
                    check(chunk.isNotEmpty() && chunk.size <= requested) { "Incomplete body" }
                    chunk.copyInto(bytes, offset)
                    offset += chunk.size
                }
                record.copy(body = bytes)
            }
        }

    suspend fun readBody(selection: TimelineEngineSelection, pointer: TimelineBodyPointer, offset: Long, maxBytes: Int): ByteArray =
        mutex.withLock {
            check(selection === mutablePublication.value.selection)
            require(offset >= 0 && maxBytes > 0 && maxBytes.toLong() <= budget.maxDecodedBodyBytes)
            store.read(selection.scope) { body(pointer, offset, maxBytes) }.also { require(it.size <= maxBytes) }
        }

    /** Releases resident ownership only. Durable ledger and evidence survive reopen and page dropping. */
    suspend fun release(selection: TimelineEngineSelection) = mutex.withLock {
        if (selection === mutablePublication.value.selection) {
            pending = null
            pendingReconcile = null
            liveFence = null
            liveReduction = null
            mutableLive.value = null
            mutablePublication.value = TimelineEnginePublication()
        }
    }

    private fun ownsLive(fence: TimelineLiveFence): Boolean =
        liveFence === fence && fence.selection === mutablePublication.value.selection

    private fun accepts(
        expected: TimelineEngineRequest?,
        request: TimelineEngineRequest,
        response: TimelineRemotePageResult,
    ): Boolean {
        if (expected !== request || request.selection !== mutablePublication.value.selection) return false
        return response.requestId == request.remote.requestId && response.selectionGeneration == request.selection.generation
    }

    private suspend fun TimelineStoreTransaction.mergeRecords(records: List<TimelineRemoteRecord>): Boolean {
        var changed = false
        for (record in records) {
            currentCoroutineContext().ensureActive()
            if (writer.merge(this, record)) changed = true
        }
        return changed
    }

    private fun validate(page: TimelineRemotePageResult.Page, budget: TimelinePageBudget) {
        require(page.records.size <= budget.maxMetadataRows)
        require(page.hasMore == (page.nextContinuation != null))
        require(page.records.map { it.identity }.toSet().size == page.records.size)
        var remaining = budget.maxDecodedBodyBytes
        for (record in page.records) {
            require(record.identity.value == record.message.id)
            require(record.encodedBodyBytes <= remaining)
            remaining -= record.encodedBodyBytes
        }
        require(page.decodedBodyBytes == budget.maxDecodedBodyBytes - remaining)
    }
}

/** Emits only after unlocking. A cancelled waiter never acquired the snapshot lock. */
private suspend inline fun <T> Mutex.withPageSnapshotTiming(action: () -> T): T {
    if (!TimelineOpenTrace.enabled()) return withLock(action = action)
    val queuedAt = TimeSource.Monotonic.markNow()
    var waitNanos: Long? = null
    var holdNanos = 0L
    try {
        return withLock {
            val acquiredAt = TimeSource.Monotonic.markNow()
            waitNanos = (acquiredAt - queuedAt).inWholeNanoseconds
            try {
                action()
            } finally {
                holdNanos = acquiredAt.elapsedNow().inWholeNanoseconds
            }
        }
    } finally {
        waitNanos?.let { wait ->
            Telemetry.event(
                "TimelineOpen", "snapshot.lock",
                "wait_ns" attr wait, "hold_ns" attr holdNanos,
            )
        }
    }
}
