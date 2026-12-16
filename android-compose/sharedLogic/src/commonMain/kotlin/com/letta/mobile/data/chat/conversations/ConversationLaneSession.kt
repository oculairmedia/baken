package com.letta.mobile.data.chat.conversations

import com.letta.mobile.data.session.SessionRepositoryGraph
import com.letta.mobile.data.repository.iroh.IrohAdminRpcChatGateway
import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.data.timeline.TimelineTransport
import com.letta.mobile.data.transport.api.IChannelTransport

/** The shell's lane reads use its live backend and existing settings; a generation retires old observers. */
class ConversationLaneSession(
    /** The same message transport used by the host's chat. */
    val transport: TimelineTransport,
    /** Client settings for this backend's read cursors. */
    val settings: SecureSettingsStore,
    /** Stable backend identity scopes persisted cursors across reconnects. */
    val backend: String,
    /** A session generation; observers are rebuilt when it changes. */
    val generation: Long,
) {
    companion object {
        /** Uses the generation's shared channel and stable backend identity. */
        fun fromGraph(graph: SessionRepositoryGraph, settings: SecureSettingsStore): ConversationLaneSession =
            fromChannel(graph.channelTransport, settings, graph.backendDescriptor.backendId.value, graph.id)

        /** Binds a host's existing timeline gateway; disconnected hosts have no observer. */
        fun forGateway(
            transport: TimelineTransport?,
            settings: SecureSettingsStore,
            graph: SessionRepositoryGraph,
        ): ConversationLaneSession? =
            transport?.let { ConversationLaneSession(it, settings, graph.backendDescriptor.backendId.value, graph.id) }

        /** Android's channel binding; message listing and stream projection are shared with desktop and web. */
        fun fromChannel(channel: IChannelTransport, settings: SecureSettingsStore, backend: String, generation: Long) =
            ConversationLaneSession(IrohAdminRpcChatGateway(channel), settings, backend, generation)
    }
}
