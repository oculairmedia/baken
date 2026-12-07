package com.letta.mobile.channel

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.letta.mobile.data.channel.CurrentConversationTracker
import com.letta.mobile.data.channel.notification.NotificationSessions
import com.letta.mobile.data.notify.AttentionDecision
import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.notify.AttentionFocus
import com.letta.mobile.data.notify.AttentionGate
import com.letta.mobile.data.notify.AttentionPrefsRepository
import com.letta.mobile.data.presence.ConversationRunRegistry
import com.letta.mobile.data.repository.api.IAgentRepository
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
    fun start(scope: CoroutineScope) {
        if (watcher?.isActive == true) return
        watcher = scope.launch { watch() }
    }
    suspend fun watch() {
        publisher.ensureChannel()
        sessions.approvals(runs.runs).collect { submit(it, null) }
    }
    fun submit(event: AttentionEvent.ApprovalNeeded, agentName: String?) {
        if (gate.decide(event) is AttentionDecision.Post) publish(event, agentName)
    }
    private fun publish(event: AttentionEvent.ApprovalNeeded, agentName: String?) {
        // Only the legacy in-app event can use the active graph's roster.
        val name = if (agentName == null && event.hostId == null)
            agentRepository.agents.value.firstOrNull { it.id.value == event.agentId }?.name else agentName
        publisher.publish(event, name)
    }
}

/** Looking at [conversationId] means the app is started and that conversation is the visible one. */
internal fun foregroundFocus(
    tracker: CurrentConversationTracker,
    appStarted: () -> Boolean = { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
): AttentionFocus = AttentionFocus { conversationId -> appStarted() && tracker.current == conversationId }
