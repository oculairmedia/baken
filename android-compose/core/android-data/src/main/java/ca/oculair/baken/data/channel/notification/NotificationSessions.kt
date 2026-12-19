package ca.oculair.baken.data.channel.notification

import ca.oculair.baken.data.notify.AttentionEvent
import ca.oculair.baken.data.notify.AttentionEvents
import ca.oculair.baken.data.presence.ConversationRunState
import ca.oculair.baken.data.push.activePushHost
import ca.oculair.baken.data.push.pushHost
import ca.oculair.baken.data.repository.timelineInspectorMessages
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.repository.api.IAllConversationsRepository
import ca.oculair.baken.data.repository.api.IConversationInspectorMessageRepository
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.runtime.ApprovalRelay
import ca.oculair.baken.data.session.SessionGraph
import ca.oculair.baken.data.session.SessionManager
import ca.oculair.baken.data.session.backendConnectionKey
import ca.oculair.baken.data.timeline.IrohAdminRpcTimelineTransport
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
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
