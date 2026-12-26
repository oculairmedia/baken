package ca.oculair.baken.ui.chat.render

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.a2ui.A2uiHistoryExtractor
import ca.oculair.baken.data.a2ui.A2uiMessage
import ca.oculair.baken.data.chat.projection.CanvasArtifactReceipt
import ca.oculair.baken.data.chat.projection.CanvasArtifactReceipts
import ca.oculair.baken.data.chat.projection.CanvasArtifactReceipts.applyTo
import ca.oculair.baken.data.chat.projection.ChatMessageListChange
import ca.oculair.baken.data.chat.projection.projectRunActivity
import ca.oculair.baken.data.chat.projection.timelineEventToUiMessage
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.timeline.DeliveryState
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineEvent
import ca.oculair.baken.data.timeline.TimelineMessageType
import ca.oculair.baken.util.Telemetry
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentList

/**
 * Platform-neutral projection of a [Timeline] snapshot into the ordered
 * [UiMessage] list (plus extracted A2UI history and the streaming-presentation
 * flags) that a chat surface renders.
 *
 * This is the streaming heart of the chat timeline: an incremental tail cache
 * recognises append-tail / replace-tail / no-change ticks so a high-frequency
 * server delta stream collapses to cheap tail updates instead of full
 * re-projections, and a [ChatMessageListChange] is emitted so the renderer can
 * skip whole-list rebuilds. It was extracted from Android's `ChatTimelineObserver`
 * so Android and desktop produce identical streaming output from the same
 * Timeline events. The class is stateful (it owns the projection cache and the
 * older-page prefix); each bound conversation should use its own instance or
 * call [reset] on rebind. It performs no IO, threading, or coalescing — callers
 * own the subscription loop and frame pacing.
 */
internal class ChatTimelineProjector {
    private var projectionCache: MutableMap<TimelineProjectionKey, CachedTimelineProjectionEvent> = mutableMapOf()
    private var lastProjectionSnapshot: CachedTimelineProjectionSnapshot? = null
    private var projectionTelemetryTick: Int = 0
    // letta-mobile-yflpp: running count of consecutive deduped no-op ticks,
    // used to throttle the uiProjection.suppressed telemetry sample.
    private var suppressedProjectionTick: Int = 0

    /**
     * Older messages fetched via pagination need to survive the next timeline
     * emission (which overwrites `messages` with live timeline contents). Hold a
     * per-conversation prefix and prepend it on every projection.
     *
     * letta-mobile: sliding-window retention. Repeated "load older" pages
     * (each [mergeOlderPage] call) used to grow this cache — and the merged
     * [ChatUiState.messages] list it feeds — without bound, defeating the
     * whole point of a windowed timeline for long-lived conversations. Both
     * are now capped at [maxResidentUiMessages]; older content beyond the cap
     * is simply dropped from residency (not deleted server-side — a scroll
     * back up re-fetches it via the same pager, just like Timeline eviction).
     */
    private var olderMessagesPrefix: Pair<String, List<UiMessage>> = "" to emptyList()

    /** Clears all per-conversation caches. Call on rebind/stop. */
    fun reset() {
        projectionCache = mutableMapOf()
        lastProjectionSnapshot = null
        projectionTelemetryTick = 0
        suppressedProjectionTick = 0
        olderMessagesPrefix = "" to emptyList()
    }

    fun olderPrefixFor(conversationId: String): List<UiMessage> {
        val (prefixConv, prefixList) = olderMessagesPrefix
        return if (prefixConv == conversationId) prefixList else emptyList()
    }

    fun mergeOlderPage(
        conversationId: String,
        olderMessages: List<UiMessage>,
        existingMessages: List<UiMessage>,
        maxResidentUiMessages: Int = DEFAULT_MAX_RESIDENT_UI_MESSAGES,
    ): List<UiMessage> {
        if (olderMessages.isEmpty()) return existingMessages

        val (prevConv, prevPrefix) = olderMessagesPrefix
        val basePrefix = if (prevConv == conversationId) prevPrefix else emptyList()
        val seenIds = HashSet<String>(basePrefix.size + olderMessages.size)
        val grown = ArrayList<UiMessage>(basePrefix.size + olderMessages.size)
        for (m in olderMessages) if (seenIds.add(m.id)) grown.add(m)
        for (m in basePrefix) if (seenIds.add(m.id)) grown.add(m)
        // Cap the pagination prefix cache itself, dropping the OLDEST entries
        // (front of the ascending-order list) once it grows past the window.
        olderMessagesPrefix = conversationId to grown.takeLastCapped(maxResidentUiMessages)

        val existingIds = existingMessages.mapTo(mutableSetOf()) { it.id }
        val merged = olderMessages.filterNot { it.id in existingIds } + existingMessages
        // Cap the actually-displayed/held message list the same way — the
        // returned list becomes ChatUiState.messages directly, independent
        // of the prefix cache above, so both must be bounded for memory to
        // stay flat regardless of how many times the user scrolls back.
        return merged.takeLastCapped(maxResidentUiMessages)
    }

    /**
     * Release-on-scroll-down: shrinks the resident message list (and the
     * backing prefix cache) back down to [keepNewest] once the user has
     * scrolled back toward the live tail, so repeated scroll-up/scroll-down
     * cycles don't leave the resident window permanently grown. The dropped
     * older messages remain fetchable — the next [mergeOlderPage] call
     * re-derives its `beforeMessageId` cursor from whatever is now the
     * oldest resident message, so "load older" keeps working correctly.
     *
     * No-op (returns [currentMessages] unchanged) when there is nothing to
     * release for [conversationId] or the list is already within budget.
     */
    fun releaseOlderPrefix(
        conversationId: String,
        currentMessages: List<UiMessage>,
        keepNewest: Int = DEFAULT_MAX_RESIDENT_UI_MESSAGES,
    ): List<UiMessage> {
        val (prefixConv, prefixList) = olderMessagesPrefix
        if (prefixConv != conversationId || prefixList.isEmpty()) return currentMessages
        if (currentMessages.size <= keepNewest) return currentMessages

        val trimmedTotal = currentMessages.takeLastCapped(keepNewest)
        val keptIds = trimmedTotal.mapTo(HashSet(trimmedTotal.size)) { it.id }
        olderMessagesPrefix = conversationId to prefixList.filter { it.id in keptIds }
        return trimmedTotal
    }

    private fun List<UiMessage>.takeLastCapped(cap: Int): List<UiMessage> =
        if (size <= cap) this else takeLast(cap)

    /**
     * Project [timeline] into a [TimelineProjection]. [prefix] is the
     * pagination prefix (see [olderPrefixFor]); [previousState] is read only for
     * telemetry context (streaming/loading flags); [isActiveRunStreaming] is
     * the transport's "turn is in flight" latch — threaded through to
     * [projectRunActivity] so [TimelineProjection.anyRunActive] (and therefore
     * the chat-presence mask) stays true across inter-tool-call gaps where no
     * `isPending=true` message is currently in `live`. Without this flag the
     * projection collapses to the same boolean as
     * [TimelineProjection.anyLettaServerLocalPending] and the Thinking chip
     * drops mid-turn between tools.
     */
    fun project(
        timeline: Timeline,
        prefix: List<UiMessage>,
        previousState: ChatUiState,
        isActiveRunStreaming: Boolean,
        ownAgentId: String? = null,
    ): TimelineProjection {
        val startedAtMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
        // letta-mobile-bglj6.13: canvas_compose receipts move across events (onto the narrating
        // message), so they are attached once over the whole timeline, after the per-event cache.
        val scope = ProjectionScope(ownAgentId, timeline, prefix, isActiveRunStreaming)
        val result = tailProjectionFastPath(scope) ?: fullProjection(scope)
        emitProjectionTelemetry(scope, result, previousState, startedAtMs)
        return result
    }

    private fun fullProjection(scope: ProjectionScope): TimelineProjection {
        val timeline = scope.timeline
        val a2uiMessages = mutableListOf<A2uiMessage>()
        val nextCache = HashMap<TimelineProjectionKey, CachedTimelineProjectionEvent>(timeline.events.size)
        val nextRecords = ArrayList<CachedTimelineProjectionEvent>(timeline.events.size)
        val live = ArrayList<UiMessage>(timeline.events.size)

        timeline.events.forEach { event ->
            val key = event.projectionKey()
            val cached = projectionCache[key]?.takeIf { it.event == event }
            val projected = if (cached != null) {
                cached
            } else {
                scope.eventsProjected++
                event.projectForCacheRecord(key, scope.ownAgentId)
            }
            nextCache[key] = projected
            nextRecords += projected
            a2uiMessages += projected.a2uiMessages
            projected.uiMessage?.let { live += scope.receipts.applyTo(event, it) }
        }
        projectionCache = nextCache

        val snapshot = CachedTimelineProjectionSnapshot(
            conversationId = timeline.conversationId,
            stablePrefixVersion = timeline.stablePrefixVersion,
            records = nextRecords,
            liveMessages = live,
            prefix = scope.prefix,
            a2uiMessages = a2uiMessages.toList(),
            toolCardCount = nextRecords.sumOf { it.toolCardCount },
            prefixToolCardCount = scope.prefix.sumOf { it.toolCardCount() },
            uiSnapshot = combineOlderPrefix(scope.prefix, live).toImmutableList(),
            tailIsAssistant = timeline.events.lastOrNull().isAssistant(),
            pendingCount = nextRecords.count { it.isLettaServerLocalPending },
            confirmedCount = nextRecords.count { it.isConfirmedVisible },
            receipts = scope.receipts,
        )
        val reusable = lastProjectionSnapshot?.takeIf { snapshot.rendersSameAs(it) }
        lastProjectionSnapshot = snapshot
        val change = if (reusable == null) ChatMessageListChange.Full else ChatMessageListChange.None
        return snapshot.result(scope, change, reusable, a2uiMessages)
    }

    private fun tailProjectionFastPath(scope: ProjectionScope): TimelineProjection? {
        val timeline = scope.timeline
        val previous = lastProjectionSnapshot ?: return null
        val change = previous.tailChange(scope) ?: return null
        val event = timeline.events.last()
        val key = event.projectionKey()
        val cached = projectionCache[key]?.takeIf { it.event == event }
        val record = cached ?: event.projectForCacheRecord(key, scope.ownAgentId)
        val replaced = previous.records.last().takeIf { change == ChatMessageListChange.ReplaceTail }
        if (replaced != null && record.rendersSameAs(replaced)) {
            // An invisible seqId/cursor tick still needs the current streaming latch.
            return previous.result(scope, ChatMessageListChange.None)
        }
        val updated = previous.advanceTail(record, replaced, scope)
        projectionCache[key] = record
        lastProjectionSnapshot = updated
        if (cached == null) scope.eventsProjected++
        return updated.result(scope, change)
    }

    private fun CachedTimelineProjectionSnapshot.advanceTail(
        incoming: CachedTimelineProjectionEvent,
        replaced: CachedTimelineProjectionEvent?,
        scope: ProjectionScope,
    ): CachedTimelineProjectionSnapshot {
        val tailUi = incoming.uiMessage?.let { scope.receipts.applyTo(incoming.event, it) }
        val retained = if (replaced?.uiMessage == null) liveMessages else liveMessages.dropLast(1)
        val live = if (tailUi == null) retained else retained + tailUi
        // Only an append can reuse the combined prefix without re-deduplicating ids.
        val combined = when {
            replaced != null -> combineOlderPrefix(prefix, live).toImmutableList()
            tailUi == null -> uiSnapshot.toPersistentList()
            else -> uiSnapshot.toMutableList().also { it.add(tailUi) }.toPersistentList()
        }
        return copy(
            stablePrefixVersion = scope.timeline.stablePrefixVersion,
            records = records.withTail(incoming, append = replaced == null),
            liveMessages = live,
            a2uiMessages = replaceSurfaceSuffix(replaced, incoming),
            toolCardCount = toolCardCount - (replaced?.toolCardCount ?: 0) + incoming.toolCardCount,
            uiSnapshot = combined,
            tailIsAssistant = incoming.event.isAssistant(),
            pendingCount = pendingCount - replaced.pendingContribution() + incoming.pendingContribution(),
            confirmedCount = confirmedCount - replaced.confirmedContribution() + incoming.confirmedContribution(),
            receipts = scope.receipts,
        )
    }

    private fun emitProjectionTelemetry(
        scope: ProjectionScope,
        projection: TimelineProjection,
        previousState: ChatUiState,
        startedAtMs: Long,
    ) {
        val timeline = scope.timeline
        // letta-mobile-yflpp DEDUPE telemetry: a no-op tick never reaches the
        // UI, so don't emit a full uiProjection.snapshot (which is what made
        // the storm look like ~20 real projections/sec in logcat). Emit a
        // throttled uiProjection.suppressed counter instead so the dedupe is
        // observable on-device (`adb logcat -s Telemetry/TimelineSync`) without
        // re-creating the spam it suppresses.
        if (projection.noChange) {
            suppressedProjectionTick++
            if (suppressedProjectionTick % SUPPRESSED_TELEMETRY_SAMPLE == 1) {
                Telemetry.event(
                    "TimelineSync",
                    "uiProjection.suppressed",
                    "conversationId" attr timeline.conversationId,
                    "eventsTotal" attr timeline.events.size,
                    "suppressedRunCount" attr suppressedProjectionTick,
                    "toolCardCount" attr projection.toolCardCount,
                    "isStreaming" attr previousState.isStreaming,
                )
            }
            return
        }
        suppressedProjectionTick = 0

        projectionTelemetryTick++
        val largeIncremental = projection.fastPath && timeline.events.size > 128
        if (largeIncremental && projectionTelemetryTick % 16 != 1) return

        Telemetry.event(
            "TimelineSync",
            "uiProjection.snapshot",
            "conversationId" attr timeline.conversationId,
            "eventsTotal" attr timeline.events.size,
            "eventsReused" attr projection.eventsReused,
            "eventsProjected" attr projection.eventsProjected,
            "prefixEventsChecked" attr projection.prefixEventsChecked,
            "messageCount" attr projection.ui.size,
            "prefixCount" attr scope.prefix.size,
            "toolCardCount" attr projection.toolCardCount,
            "fastPath" attr projection.fastPath,
            "isStreaming" attr previousState.isStreaming,
            "isLoadingMessages" attr previousState.isLoadingMessages,
            "isLoadingOlderMessages" attr previousState.isLoadingOlderMessages,
            "isHydrating" attr previousState.isLoadingMessages,
            // The timeline observer is downstream of reconcile emissions today;
            // no in-flight reconcile flag is exposed here yet. Keep the field
            // present so load-pressure telemetry has a stable schema.
            "isReconciling" attr false,
            durationMs = kotlin.time.Clock.System.now().toEpochMilliseconds() - startedAtMs,
        )
    }

    private fun combineOlderPrefix(
        prefix: List<UiMessage>,
        live: List<UiMessage>,
    ): List<UiMessage> {
        val seenIds = HashSet<String>(live.size + prefix.size)
        val combined = ArrayList<UiMessage>(live.size + prefix.size)
        for (m in prefix) if (seenIds.add(m.id)) combined.add(m)
        for (m in live) if (seenIds.add(m.id)) combined.add(m)
        return combined
    }

    private fun TimelineEvent.projectForCacheRecord(
        key: TimelineProjectionKey,
        ownAgentId: String?,
    ): CachedTimelineProjectionEvent {
        val extractedA2uiMessages = mutableListOf<A2uiMessage>()
        val uiMessage = timelineEventToUiMessage(this, ownAgentId)
            ?.extractA2uiHistoryInto(extractedA2uiMessages)
            ?.takeUnless { it.isEmptyAfterA2uiExtraction() }
        return CachedTimelineProjectionEvent(
            key = key,
            event = this,
            uiMessage = uiMessage,
            a2uiMessages = extractedA2uiMessages.toList(),
            toolCardCount = uiMessage?.toolCardCount() ?: 0,
            isLettaServerLocalPending = isLettaServerLocalPending(),
            isConfirmedVisible = this is TimelineEvent.Confirmed && uiMessage != null,
        )
    }

    private fun TimelineEvent.projectionKey(): TimelineProjectionKey = when (this) {
        is TimelineEvent.Confirmed -> TimelineProjectionKey("confirmed", serverId, messageType.name)
        is TimelineEvent.Local -> TimelineProjectionKey("local", otid, messageType.name)
    }

    private fun UiMessage.toolCardCount(): Int =
        (toolCalls?.size ?: standaloneCardCount()) + artifacts.size

    private fun UiMessage.standaloneCardCount(): Int {
        if (role == "tool" || generatedUi != null) return 1
        return if (approvalRequest != null || approvalResponse != null) 1 else 0
    }

    private fun TimelineEvent.isLettaServerLocalPending(): Boolean =
        this is TimelineEvent.Local && deliveryState == DeliveryState.SENDING

    private fun UiMessage.extractA2uiHistoryInto(out: MutableList<A2uiMessage>): UiMessage {
        if (role != "assistant" || content.isBlank()) return this
        val extraction = A2uiHistoryExtractor.extract(content)
        if (extraction.messages.isEmpty()) return this
        out += extraction.messages
        return copy(content = extraction.content)
    }

    private fun UiMessage.isEmptyAfterA2uiExtraction(): Boolean {
        if (content.isNotBlank() || generatedUi != null) return false
        if (!toolCalls.isNullOrEmpty() || approvalRequest != null) return false
        if (approvalResponse != null || attachments.isNotEmpty()) return false
        return artifacts.isEmpty()
    }

    private companion object {
        // Sample rate for the deduped no-op telemetry counter so a long
        // suppressed run doesn't itself become spam.
        const val SUPPRESSED_TELEMETRY_SAMPLE = 32
    }
}

/**
 * Sliding-window resident cap for the pagination prefix cache AND the merged
 * [ChatUiState.messages] list [ChatTimelineProjector.mergeOlderPage] returns.
 *
 * Must stay above `Timeline`'s own resident cap
 * (`DEFAULT_MAX_RESIDENT_EVENTS` + `DEFAULT_EVICT_BUFFER`, currently 2200) —
 * `existingMessages` passed into [ChatTimelineProjector.mergeOlderPage] can
 * itself be all-live (no pagination prefix yet) once a long conversation's
 * Timeline has grown to its own cap, and this method trims from the oldest
 * end regardless of whether that's prefix or live content. Setting this
 * below the Timeline cap would trim live messages out of the pager's
 * immediate return value, only to have the very next live projection tick
 * restore them in full (since `project()` itself is uncapped) — a pointless
 * flicker. Comfortably above the Timeline cap, this only ever bounds
 * pathological repeated scroll-back on a long-lived conversation.
 */
private const val DEFAULT_MAX_RESIDENT_UI_MESSAGES = 3000

/**
 * Output of [ChatTimelineProjector.project]: the ordered UI message list, the
 * cheap [ChatMessageListChange] hint, extracted A2UI history, and the aggregate
 * flags a chat surface uses to derive streaming/typing presentation.
 */
data class TimelineProjection(
    val ui: ImmutableList<UiMessage>,
    val tailIsAssistant: Boolean,
    val anyLettaServerLocalPending: Boolean,
    /**
     * True iff any run in the projection still has an
     * active `projectRunActivity` (i.e. an unresolved run). Computed by
     * grouping the just-projected `live` messages by `runId` and asking the
     * projection layer (`RunActivityProjection.projectRunActivity`) whether
     * any run is still active. Today this collapses to the same boolean as
     * [anyLettaServerLocalPending] because the only way a run is active is
     * via a `isPending=true` Local+SENDING message — but the projection
     * owns the semantic so the presence mask reads the projection fact, not
     * an implementation detail of how pending is counted.
     */
    val anyRunActive: Boolean,
    val anyConfirmed: Boolean,
    val a2uiMessages: List<A2uiMessage>,
    val toolCardCount: Int,
    val eventsReused: Int,
    val eventsProjected: Int,
    val prefixEventsChecked: Int,
    val fastPath: Boolean,
    val messageListChange: ChatMessageListChange,
    /**
     * True when this projection is byte-identical to the
     * previously applied one (a no-op streaming tick). The collector skips the
     * uiState write and emits suppressed telemetry instead of a full
     * uiProjection.snapshot.
     */
    val noChange: Boolean = false,
)

private fun TimelineEvent?.isAssistant(): Boolean =
    this is TimelineEvent.Confirmed && messageType == TimelineMessageType.ASSISTANT

private fun CachedTimelineProjectionEvent?.pendingContribution(): Int = if (this?.isLettaServerLocalPending == true) 1 else 0

private fun CachedTimelineProjectionEvent?.confirmedContribution(): Int = if (this?.isConfirmedVisible == true) 1 else 0

/** This list with [tail] appended, or in place of its last entry. */
private fun <T> List<T>.withTail(tail: T, append: Boolean): List<T> = if (append) this + tail else dropLast(1) + tail

private class ProjectionScope(
    val ownAgentId: String?,
    val timeline: Timeline,
    val prefix: List<UiMessage>,
    val isActiveRunStreaming: Boolean,
) {
    val receipts = CanvasArtifactReceipts.attach(timeline.events)
    var eventsProjected = 0
}

private data class CachedTimelineProjectionSnapshot(
    val conversationId: String,
    val stablePrefixVersion: Long,
    val records: List<CachedTimelineProjectionEvent>,
    val liveMessages: List<UiMessage>,
    val prefix: List<UiMessage>,
    val a2uiMessages: List<A2uiMessage>,
    val toolCardCount: Int,
    val prefixToolCardCount: Int,
    val uiSnapshot: ImmutableList<UiMessage>,
    val tailIsAssistant: Boolean,
    val pendingCount: Int,
    val confirmedCount: Int,
    val receipts: Map<String, List<CanvasArtifactReceipt>>,
) {
    private val totalCards get() = prefixToolCardCount + toolCardCount
    private val anyPending get() = pendingCount > 0
    private val anyConfirmed get() = confirmedCount > 0

    fun tailChange(scope: ProjectionScope): ChatMessageListChange? {
        val timeline = scope.timeline
        // Receipts can move onto an earlier row. A changed prefix, or a reconnect
        // with no previous records, also requires a full projection.
        if (receipts != scope.receipts || prefix !== scope.prefix) return null
        if (conversationId != timeline.conversationId || records.isEmpty()) return null
        return when (timeline.events.size) {
            records.size -> ChatMessageListChange.ReplaceTail.takeIf { timeline.stablePrefixVersion == stablePrefixVersion }
            records.size + 1 -> ChatMessageListChange.AppendTail.takeIf { timeline.stablePrefixVersion == stablePrefixVersion + 1 }
            else -> null
        }
    }

    fun replaceSurfaceSuffix(
        replaced: CachedTimelineProjectionEvent?,
        incoming: CachedTimelineProjectionEvent,
    ): List<A2uiMessage> {
        val removed = replaced?.a2uiMessages?.size ?: 0
        val retained = if (removed == 0) a2uiMessages else a2uiMessages.subList(0, a2uiMessages.size - removed)
        return retained + incoming.a2uiMessages
    }

    // Empty open/close heartbeats are always full projections. Activity is
    // intentionally not a rendering difference: the transport latch can flip alone.
    fun rendersSameAs(other: CachedTimelineProjectionSnapshot): Boolean {
        if (uiSnapshot.isEmpty() || conversationId != other.conversationId) return false
        if (uiSnapshot != other.uiSnapshot || a2uiMessages != other.a2uiMessages) return false
        return sameIndicators(other)
    }

    private fun sameIndicators(other: CachedTimelineProjectionSnapshot): Boolean {
        if (anyPending != other.anyPending || anyConfirmed != other.anyConfirmed) return false
        return tailIsAssistant == other.tailIsAssistant && totalCards == other.totalCards
    }

    private fun active(scope: ProjectionScope): Boolean = liveMessages.groupBy { it.runId }
        .any { (_, messages) -> projectRunActivity(messages, scope.isActiveRunStreaming)?.isActive == true }

    fun result(
        scope: ProjectionScope,
        change: ChatMessageListChange,
        reusable: CachedTimelineProjectionSnapshot? = null,
        fullSurfaces: List<A2uiMessage>? = null,
    ): TimelineProjection {
        return TimelineProjection(
            ui = reusable?.uiSnapshot ?: uiSnapshot,
            tailIsAssistant = tailIsAssistant,
            anyLettaServerLocalPending = anyPending,
            anyRunActive = active(scope),
            anyConfirmed = anyConfirmed,
            a2uiMessages = reusable?.a2uiMessages ?: fullSurfaces ?: a2uiMessages,
            toolCardCount = totalCards,
            eventsReused = records.size - scope.eventsProjected,
            eventsProjected = scope.eventsProjected,
            prefixEventsChecked = 0,
            fastPath = fullSurfaces == null,
            messageListChange = change,
            noChange = change == ChatMessageListChange.None,
        )
    }
}

private data class TimelineProjectionKey(
    val source: String,
    val id: String,
    val type: String,
)

private data class CachedTimelineProjectionEvent(
    val key: TimelineProjectionKey,
    val event: TimelineEvent,
    val uiMessage: UiMessage?,
    val a2uiMessages: List<A2uiMessage>,
    val toolCardCount: Int,
    val isLettaServerLocalPending: Boolean,
    val isConfirmedVisible: Boolean,
) {
    /**
     * True when this record renders identically to [other] —
     * same projected UiMessage, same extracted a2ui messages, and same
     * projection-relevant flags. Deliberately ignores the raw [TimelineEvent]
     * (and thus non-rendered fields like seqId/liveCursor) so a streaming tick
     * that changed nothing visible is treated as a no-op. UiMessage and
     * A2uiMessage are data classes, so == is a deep content compare.
     */
    fun rendersSameAs(other: CachedTimelineProjectionEvent): Boolean {
        if (key != other.key || uiMessage != other.uiMessage) return false
        if (toolCardCount != other.toolCardCount || isLettaServerLocalPending != other.isLettaServerLocalPending) return false
        return isConfirmedVisible == other.isConfirmedVisible && a2uiMessages == other.a2uiMessages
    }
}
