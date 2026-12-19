package ca.oculair.baken.data.timeline

import ca.oculair.baken.util.attr
import ca.oculair.baken.util.Telemetry

internal object ObserverStreamPromotionTelemetry {
    data class Event(
        val stableServerId: String,
        val incomingServerId: String,
        val runId: String?,
        val mergedLen: Int,
        val conversationId: String,
    )

    fun emit(event: Event) {
        if (!Telemetry.isChatHotPathDebugEnabled()) return
        Telemetry.event(
            "TimelineSync",
            "streamSubscriber.forwardGrowthMerged",
            "reason" attr "observerPromotionOffTail",
            "serverId" attr event.stableServerId,
            "incomingServerId" attr event.incomingServerId,
            "runId" attr (event.runId ?: "<null>"),
            "mergedLen" attr event.mergedLen,
            "conversationId" attr event.conversationId,
            level = Telemetry.Level.DEBUG,
        )
    }
}
