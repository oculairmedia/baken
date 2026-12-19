package ca.oculair.baken.channel

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import ca.oculair.baken.data.channel.CurrentConversationTracker
import ca.oculair.baken.data.channel.notification.NotificationSessions
import ca.oculair.baken.data.notify.AttentionDecision
import ca.oculair.baken.data.notify.AttentionEvent
import ca.oculair.baken.data.notify.AttentionFocus
import ca.oculair.baken.data.notify.AttentionGate
import ca.oculair.baken.data.notify.AttentionPrefsRepository
import ca.oculair.baken.data.presence.ConversationRunRegistry
import ca.oculair.baken.data.repository.api.IAgentRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AndroidApprovalAttention @Inject constructor(
    private val runs: ConversationRunRegistry,
    private val prefs: AttentionPrefsRepository,
    private val tracker: CurrentConversationTracker,
    private val agentRepository: IAgentRepository,
    private val publisher: ApprovalNotificationPublisher,
    private val sessions: NotificationSessions,
) {
    private val gate = AttentionGate(prefs = { prefs.prefs.value }, focus = foregroundFocus(tracker))
    private var watcher: Job? = null

    @Synchronized
    fun start(scope: CoroutineScope, canPublish: () -> Boolean = { true }) {
        if (watcher?.isActive == true) return
        watcher = scope.launch { watch(canPublish) }
    }
    suspend fun watch(canPublish: () -> Boolean = { true }) {
        publisher.ensureChannel()
        sessions.approvals(runs.runs).collect { event -> if (canPublish()) submit(event, null) }
    }
    fun submit(event: AttentionEvent.ApprovalNeeded, agentName: String?) {
        if (gate.decide(event) !is AttentionDecision.Post) return
        val name = if (agentName == null && event.hostId == null)
            agentRepository.agents.value.firstOrNull { it.id.value == event.agentId }?.name else agentName
        publisher.publish(event, name)
    }
}

internal fun foregroundFocus(
    tracker: CurrentConversationTracker,
    appStarted: () -> Boolean = { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
): AttentionFocus = AttentionFocus { conversationId -> appStarted() && tracker.current == conversationId }
