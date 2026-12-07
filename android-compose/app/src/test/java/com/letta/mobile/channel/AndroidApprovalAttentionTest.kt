package com.letta.mobile.channel

import com.letta.mobile.data.channel.CurrentConversationTracker
import com.letta.mobile.data.channel.notification.NotificationSessions
import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.notify.AttentionEvents
import com.letta.mobile.data.notify.StoredAttentionPrefs
import com.letta.mobile.data.presence.ConversationRunRegistry
import com.letta.mobile.data.presence.ConversationRunState
import com.letta.mobile.data.presence.RunPhase
import com.letta.mobile.data.repository.api.IAgentRepository
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidApprovalAttentionTest {
    @Test
    fun repeatedStartKeepsOneCollectorThatPublishesNewApprovals() = runTest {
        val runs = ConversationRunRegistry()
        val repository = mockk<IAgentRepository> {
            every { agents } returns MutableStateFlow(emptyList())
        }
        val publisher = mockk<ApprovalNotificationPublisher>(relaxed = true)
        val attention = AndroidApprovalAttention(
            runs,
            StoredAttentionPrefs(InMemorySecureSettingsStore()),
            CurrentConversationTracker(),
            repository,
            publisher,
            notificationSessions(runs),
        )

        attention.start(backgroundScope)
        attention.start(backgroundScope)
        runCurrent()
        runs.publish(parked("request-first"))
        runCurrent()

        attention.start(backgroundScope)
        runCurrent()
        runs.publish(parked("request-second"))
        runCurrent()

        verify(exactly = 1) { publisher.ensureChannel() }
        verify(exactly = 1) { publisher.publish(notification("request-first"), null) }
        verify(exactly = 1) { publisher.publish(notification("request-second"), null) }
    }

    @Test
    fun liveApprovalsUseTheCurrentPhonePolicyWithoutRestartingTheWatcher() = runTest {
        val runs = ConversationRunRegistry()
        val repository = mockk<IAgentRepository> {
            every { agents } returns MutableStateFlow(emptyList())
        }
        val publisher = mockk<ApprovalNotificationPublisher>(relaxed = true)
        val attention = AndroidApprovalAttention(
            runs,
            StoredAttentionPrefs(InMemorySecureSettingsStore()),
            CurrentConversationTracker(),
            repository,
            publisher,
            notificationSessions(runs),
        )
        var allowed = false

        attention.start(backgroundScope) { allowed }
        runCurrent()
        runs.publish(parked("paused"))
        runCurrent()

        allowed = true
        runs.publish(parked("enabled"))
        runCurrent()

        allowed = false
        runs.publish(parked("permission-revoked"))
        runCurrent()

        verify(exactly = 1) { publisher.ensureChannel() }
        verify(exactly = 0) { publisher.publish(notification("paused"), null) }
        verify(exactly = 1) { publisher.publish(notification("enabled"), null) }
        verify(exactly = 0) { publisher.publish(notification("permission-revoked"), null) }
    }

    private fun notificationSessions(runs: ConversationRunRegistry): NotificationSessions = mockk {
        every { approvals(runs.runs) } returns flow {
            var previous = emptyMap<String, ConversationRunState>()
            runs.runs.collect { current ->
                AttentionEvents.approvalsRaised(previous, current).forEach { emit(it) }
                previous = current
            }
        }
    }

    private fun parked(requestId: String) = ConversationRunState(
        conversationId = "conv-test",
        agentId = "agent-test",
        phase = RunPhase.AWAITING_INPUT,
        toolName = "Read",
        awaitingApprovalId = requestId,
    )

    private fun notification(requestId: String) =
        AttentionEvent.ApprovalNeeded("agent-test", "conv-test", requestId, "Read")
}
