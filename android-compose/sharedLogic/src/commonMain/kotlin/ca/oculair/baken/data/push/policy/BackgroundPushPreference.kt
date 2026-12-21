package ca.oculair.baken.data.push.policy

import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.push.PushTransportStatus
import ca.oculair.baken.data.session.SessionRepositoryGraph
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

enum class BackgroundPushPreference { Auto, AlwaysConnected, Disabled }

/** A push registration cannot carry a live response. Host-only activity and pending approvals need no stream lease. */
fun SessionRepositoryGraph.needsLiveReplyDelivery(): Flow<Boolean> = activeTurns?.states?.map { states ->
    states.values.any { turn ->
        val receiving = turn.phase == ActiveTurnPhase.Thinking || turn.phase == ActiveTurnPhase.ToolExecuting
        receiving && channelTransport.hasActiveChatTurn(turn.conversationId.value)
    }
}?.distinctUntilChanged() ?: flowOf(false)

/** Whether this phone needs the legacy persistent transport for its current registration. */
fun shouldRunForegroundPushService(
    preference: BackgroundPushPreference,
    status: PushTransportStatus,
    hasNotificationPermission: Boolean,
): Boolean = hasNotificationPermission && when (preference) {
    BackgroundPushPreference.Disabled -> false
    BackgroundPushPreference.AlwaysConnected -> true
    BackgroundPushPreference.Auto -> status !is PushTransportStatus.Active && status != PushTransportStatus.Resolving
}
