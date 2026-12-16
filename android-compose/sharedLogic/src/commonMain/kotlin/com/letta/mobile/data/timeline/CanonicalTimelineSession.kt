package com.letta.mobile.data.timeline

import com.letta.mobile.data.timeline.snapshot.TimelineScope
import com.letta.mobile.data.timeline.snapshot.TimelineSnapshotCodec
import com.letta.mobile.data.model.LettaMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect

/** Host-neutral session. Transport calls happen outside the engine storage mutex. */
class CanonicalTimelineSession(
    store: TimelineBoundedStore,
    private val transport: TimelineTransport,
    private val scope: TimelineScope,
    enabled: Boolean = false,
    budget: TimelinePageBudget = TimelinePageBudget(64, 2L * 1024 * 1024),
) {
    val engine = CanonicalTimelineEngine(
        store, TimelineExactCanonicalWriter(scope, minOf(budget.maxDecodedBodyBytes, Int.MAX_VALUE.toLong()).toInt()),
        budget, enabled,
    )
    val publication = engine.publication
    val live = engine.live

    suspend fun open(target: TimelineMessageId? = null): TimelineEngineOpen = engine.open(scope, target)

    suspend fun loadOlder(selection: TimelineEngineSelection): TimelineEnginePageOutcome {
        val request = engine.beginPage(selection)
        return when (val response = transport.listConversationMessagePage(request.remote)) {
            is TimelineRemotePageResult.Page -> engine.applyPage(request, response)
            is TimelineRemotePageResult.NoProgress -> engine.rejectNoProgress(request, response)
        }
    }

    suspend fun beginLive(selection: TimelineEngineSelection): TimelineLiveFence = engine.beginLive(selection)

    val status: Flow<TimelineSessionStatus> = live.map { it.sessionStatus(scope.agentId) }

    /** Compute from the same resident snapshot used by the host; no history cache or hidden ownership. */
    fun projectLive(presented: Map<TimelineMessageId, Long>): List<com.letta.mobile.data.chat.projection.ChatRenderItem> {
        val current = live.value ?: return emptyList()
        return current.unpresentedEvents(presented).mapNotNull { event ->
            val message = com.letta.mobile.data.chat.projection.timelineEventToUiMessage(event, scope.agentId)
                ?: return@mapNotNull null
            com.letta.mobile.data.chat.projection.ChatRenderItem.Single(
                message, com.letta.mobile.ui.common.GroupPosition.None,
                keyOverride = "live-${event.serverId}",
            )
        }.reversed()
    }

    /** Collect in a host-owned selection job. Backpressure retains at most one terminal block. */
    suspend fun collectLive(selection: TimelineEngineSelection) {
        var fence: TimelineLiveFence? = null
        transport.streamConversation(scope.conversationId).collect { raw ->
            val frame = decodeFrame(raw)
            if (frame == TimelineStreamFrame.Heartbeat) return@collect
            if (fence == null) {
                live.first { it == null }
                fence = beginLive(selection)
            }
            check(ingest(checkNotNull(fence), frame)) { "Selection or live fence expired" }
            if (frame == TimelineStreamFrame.Done) fence = null
        }
    }

    /** Unknown raw protocol payloads fail visibly, never silently disappear. */
    fun decodeFrame(frame: TimelineStreamFrame): TimelineStreamFrame {
        if (frame !is TimelineStreamFrame.RawEvent) return frame
        require(frame.data.encodeToByteArray().size.toLong() <= engine.budget.maxDecodedBodyBytes)
        return when {
            frame.data.trim() == "[DONE]" -> TimelineStreamFrame.Done
            frame.event == "heartbeat" -> TimelineStreamFrame.Heartbeat
            else -> TimelineStreamFrame.Message(TimelineSnapshotCodec.json.decodeFromString(LettaMessage.serializer(), frame.data))
        }
    }

    suspend fun ingest(fence: TimelineLiveFence, frame: TimelineStreamFrame): Boolean = engine.ingest(fence, decodeFrame(frame))

    suspend fun releaseTerminalOverlay(fence: TimelineLiveFence): Boolean = engine.releaseTerminalOverlay(fence)

    suspend fun acknowledgeSettlement(fence: TimelineLiveFence, presented: Map<TimelineMessageId, Long>): Boolean =
        engine.acknowledgeSettlement(fence, presented)

    suspend fun close(selection: TimelineEngineSelection) = engine.release(selection)
}
