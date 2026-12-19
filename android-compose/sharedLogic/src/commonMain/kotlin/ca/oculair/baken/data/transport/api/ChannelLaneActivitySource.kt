package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.lanes.LaneActivitySource
import ca.oculair.baken.data.lanes.LaneArrival
import ca.oculair.baken.data.transport.ServerFrame
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map

/** Adapts the session channel's persisted inbox pushes while the host advertises support. */
internal fun channelLaneActivitySource(transport: IChannelTransport): LaneActivitySource = object : LaneActivitySource {
    override val available: Boolean get() = ServerFrame.ConversationActivity.CAPABILITY in transport.hostCapabilities

    override fun arrivals() = transport.events
        .filterIsInstance<ServerFrame.ConversationActivity>()
        .filter { available }
        .filter { it.milestone == "persisted" }
        .map { LaneArrival(it.agentId, it.conversationId, it.sourceMessageId) }
}
