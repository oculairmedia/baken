package com.letta.mobile.data.channel.notification

import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.notify.AttentionEvents
import com.letta.mobile.data.presence.ConversationRunState
import com.letta.mobile.data.push.activePushHost
import com.letta.mobile.data.push.pushHost
import com.letta.mobile.data.repository.timelineInspectorMessages
import com.letta.mobile.data.repository.api.IAgentRepository
import com.letta.mobile.data.repository.api.IAllConversationsRepository
import com.letta.mobile.data.repository.api.IConversationInspectorMessageRepository
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.runtime.ApprovalRelay
import com.letta.mobile.data.session.SessionGraph
import com.letta.mobile.data.session.SessionManager
import com.letta.mobile.data.session.backendConnectionKey
import com.letta.mobile.data.timeline.IrohAdminRpcTimelineTransport
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.data.transport.ServerFrame
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance

/** The selected graph's notification reads; every repository stays pinned to that graph. */
class HeartbeatReads(
    val hostId: String?,
    val conversations: IAllConversationsRepository,
    val agents: IAgentRepository,
    val messages: IConversationInspectorMessageRepository,
    val isCurrent: () -> Boolean,
)

/** Captures Android session bindings for heartbeat and in-app approval notifications. */
@Singleton
class NotificationSessions @Inject constructor(
    private val sessions: Lazy<SessionManager>,
    private val settings: ISettingsRepository,
) {
    fun heartbeat(): HeartbeatReads? {
        val graph = sessions.get().current
        if (!isCurrent(graph)) return null
        val expectedHost = graph.capturedConfig?.pushHost()
        if (expectedHost != null && verifiedHost(graph) != expectedHost) return null
        return HeartbeatReads(
            expectedHost,
            graph.allConversationsRepository,
            graph.agentRepository,
            timelineInspectorMessages(IrohAdminRpcTimelineTransport(graph.channelTransport, settings)),
            { isCurrent(graph) && (expectedHost == null || verifiedHost(graph) == expectedHost) },
        )
    }

    fun approvals(legacyRuns: StateFlow<Map<String, ConversationRunState>>): Flow<AttentionEvent.ApprovalNeeded> =
        channelFlow<AttentionEvent.ApprovalNeeded> {
            var previousGraph: SessionGraph? = null
            sessions.get().currentGraph.collectLatest { graph ->
                val keepInitialLegacy = previousGraph == null
                previousGraph = graph
                if (graph.capturedConfig?.pushHost() == null) {
                    collectLegacy(graph, legacyRuns, keepInitialLegacy)
                } else {
                    graph.channelTransport.state.collectLatest connected@{ state ->
                        if (state !is ChannelTransportState.Connected) return@connected
                        if (ApprovalRelay.CAPABILITY in graph.channelTransport.hostCapabilities) {
                            collectRelay(graph)
                        } else {
                            collectLegacy(graph, legacyRuns, keepInitial = false)
                        }
                    }
                }
            }
        }.filter { event -> event.hostId == null || verifiedHost(sessions.get().current) == event.hostId }

    private suspend fun ProducerScope<AttentionEvent.ApprovalNeeded>.collectLegacy(
        graph: SessionGraph,
        runs: StateFlow<Map<String, ConversationRunState>>,
        keepInitial: Boolean,
    ) {
        // After a graph switch, the app-wide registry may still hold the retired graph's snapshot.
        var previous = if (keepInitial) emptyMap() else runs.value
        runs.collect { current ->
            if (isCurrent(graph)) AttentionEvents.approvalsRaised(previous, current).forEach { send(it) }
            previous = current
        }
    }

    private suspend fun ProducerScope<AttentionEvent.ApprovalNeeded>.collectRelay(graph: SessionGraph) {
        graph.channelTransport.events.filterIsInstance<ServerFrame.PendingApprovalsUpdated>().collect { frame ->
            val host = verifiedHost(graph) ?: return@collect
            val snapshot = frame.decode()
            if (snapshot.agentId.isBlank() || snapshot.conversationId.isBlank()) return@collect
            snapshot.approvals.forEach {
                send(AttentionEvent.ApprovalNeeded(snapshot.agentId, snapshot.conversationId, it.approvalId, it.toolName, host))
            }
        }
    }

    private fun isCurrent(graph: SessionGraph): Boolean =
        sessions.get().current === graph &&
            graph.capturedConfig?.backendConnectionKey() == settings.activeConfig.value?.backendConnectionKey()

    private fun verifiedHost(graph: SessionGraph): String? =
        graph.channelTransport.hostNodeId?.takeIf { host ->
            isCurrent(graph) && graph.capturedConfig?.pushHost() == host && settings.activePushHost() == host
        }
}
