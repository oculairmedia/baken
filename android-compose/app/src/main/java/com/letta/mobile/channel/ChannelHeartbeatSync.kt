package com.letta.mobile.channel

import androidx.work.ListenableWorker
import com.letta.mobile.data.channel.notification.HeartbeatReads
import com.letta.mobile.data.channel.NotificationCandidatePhase
import com.letta.mobile.data.channel.NotificationCandidateSource
import com.letta.mobile.data.channel.NotificationDeliveryCandidate
import com.letta.mobile.data.channel.notification.NotificationSessions
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.repository.ConversationInspectorMessage
import com.letta.mobile.data.notify.notificationKeyOnHost
import com.letta.mobile.data.repository.api.IConversationInspectorMessageRepository
import com.letta.mobile.data.repository.api.ISettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ChannelHeartbeatSync @Inject constructor(
    private val settingsRepository: ISettingsRepository,
    private val sessions: NotificationSessions,
    private val syncStateStore: IChannelSyncStateStore,
    private val notificationDeliveryCoordinator: NotificationDeliveryCoordinator,
) {
    suspend fun run(): ListenableWorker.Result {
        if (settingsRepository.getActiveConfig().first() == null) {
            return ListenableWorker.Result.success()
        }

        val read = sessions.heartbeat() ?: return ListenableWorker.Result.retry()
        val conversations = read.loadConversations() ?: return ListenableWorker.Result.retry()
        if (conversations.isEmpty()) return ListenableWorker.Result.success()
        val agentNames = read.agentNames()
        for (conversation in conversations) {
            if (!read.isCurrent()) break
            processConversation(read, conversation, agentNames[conversation.agentId.value].orEmpty())
        }
        return ListenableWorker.Result.success()
    }

    private suspend fun HeartbeatReads.loadConversations(): List<Conversation>? {
        val repository = conversations
        val loaded = repository.hasFreshConversations(maxAgeMs = 60_000) || runCatching { repository.refresh() }.isSuccess
        if (!loaded) return null
        return repository.conversations.value
    }

    private suspend fun HeartbeatReads.agentNames(): Map<String, String> {
        val agentRepository = agents
        // Request only labels for notifications; use cached agents if the summary request fails.
        return runCatching { agentRepository.listAgentSummaries() }
            .map { summaries -> summaries.associate { it.id.value to it.name } }
            .getOrElse { agentRepository.agents.value.associate { it.id.value to it.name } }

    }

    private suspend fun processConversation(
        read: HeartbeatReads,
        conversation: Conversation,
        agentName: String,
    ) {
        val lastActivityAt = conversation.lastActivityAt ?: return
        val conversationKey = ChannelSyncKey(notificationKeyOnHost(conversation.id.value, read.hostId))
        val previousProcessedAt = syncStateStore.getProcessedLastActivityAt(conversationKey)
        if (previousProcessedAt == lastActivityAt) {
            return
        }

        val scan = read.scanConversation(conversation.id, previousProcessedAt) ?: return
        if (!read.isCurrent()) return
        if (previousProcessedAt == null) {
            syncStateStore.setProcessedLastActivityAt(conversationKey, lastActivityAt)
            scan.latestNotifiable?.notificationId()?.let { syncStateStore.setLastNotifiedMessageId(conversationKey, it) }
            return
        }

        scan.latestNotifiable?.let { submitNotification(read, conversation, agentName, it) }
        // Only advance the baseline once the scan has actually settled the
        // unprocessed gap; a capped scan that found nothing may still have a
        // notifiable buried under deeper chatter, and jumping the baseline
        // over it would skip that message permanently (the next heartbeat
        // retries instead).
        if (scan.latestNotifiable != null || scan.coveredGap) {
            syncStateStore.setProcessedLastActivityAt(conversationKey, lastActivityAt)
        }
    }

    private suspend fun HeartbeatReads.scanConversation(id: ConversationId, baseline: String?): NotifiableScan? =
        try {
            scanForLatestNotifiable(messages, id, baseline)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    private fun submitNotification(
        read: HeartbeatReads,
        conversation: Conversation,
        agentName: String,
        latest: ConversationInspectorMessage,
    ) {
        notificationDeliveryCoordinator.submit(
            NotificationDeliveryCandidate(
                conversationId = conversation.id.value,
                agentId = conversation.agentId.value,
                agentName = agentName,
                conversationSummary = conversation.summary,
                messageId = latest.notificationId(),
                runId = latest.runId,
                source = NotificationCandidateSource.HeartbeatFallback,
                phase = NotificationCandidatePhase.Settled,
                previewText = latest.summary,
                isFinal = true,
                hostId = read.hostId,
            ),
        )
    }

    /**
     * Newest-first scan for the latest notifiable message. Starts with a
     * small window and, when a full window comes back all chatter
     * (reasoning/tool-call/tool-return noise), widens it until a notifiable
     * turns up, the scan reaches messages at-or-before [previousProcessedAt],
     * the conversation start is reached, or [MAX_SCAN_PAGES] bounds the cost.
     */
    private suspend fun scanForLatestNotifiable(
        messageRepository: IConversationInspectorMessageRepository,
        conversationId: ConversationId,
        previousProcessedAt: String?,
    ): NotifiableScan {
        for (page in 1..MAX_SCAN_PAGES) {
            val windowSize = LATEST_MESSAGE_WINDOW * page
            val messages = messageRepository.fetchLatestConversationInspectorMessages(
                conversationId = conversationId,
                limit = windowSize,
            )

            // Newest-first window, so the first notifiable hit is the latest one.
            val latestNotifiable = messages.firstOrNull { it.isNotifiable() }
            if (latestNotifiable != null) {
                return NotifiableScan(latestNotifiable, coveredGap = true)
            }
            // A short window means the conversation start was reached.
            if (messages.size < windowSize) {
                return NotifiableScan(latestNotifiable = null, coveredGap = true)
            }
            // Timestamps are ISO-8601 UTC, so string comparison orders them.
            val reachedBaseline = previousProcessedAt != null &&
                messages.any { message -> message.date?.let { it <= previousProcessedAt } == true }
            if (reachedBaseline) {
                return NotifiableScan(latestNotifiable = null, coveredGap = true)
            }
        }
        return NotifiableScan(latestNotifiable = null, coveredGap = false)
    }

    private data class NotifiableScan(
        val latestNotifiable: ConversationInspectorMessage?,
        /** Whether the scan settled the whole gap since the processed baseline. */
        val coveredGap: Boolean,
    )

    private val Conversation.lastActivityAt: String? get() = lastMessageAt ?: updatedAt ?: createdAt

    private fun ConversationInspectorMessage.isNotifiable(): Boolean {
        if (summary.isBlank()) {
            return false
        }

        return messageType in NOTIFIABLE_MESSAGE_TYPES
    }

    companion object {
        /**
         * Newest-first page size for the notifiable-message scan. The
         * heartbeat only needs the most recent notifiable message; the old
         * oldest-first 200-message fetch could never see past a
         * conversation's first 200 messages and pulled up to 20k records per
         * sync across 100 conversations (letta-mobile-e9vca).
         */
        private const val LATEST_MESSAGE_WINDOW = 25

        /**
         * Bound on how far a scan widens when full windows keep coming back
         * all chatter: window sizes escalate to LATEST_MESSAGE_WINDOW *
         * MAX_SCAN_PAGES before the scan gives up for this heartbeat (and
         * leaves the baseline in place so the next one retries).
         */
        private const val MAX_SCAN_PAGES = 3

        private val NOTIFIABLE_MESSAGE_TYPES = setOf(
            "assistant_message",
            "system_message",
            "approval_request_message",
            "approval_response_message",
        )
    }
}

private fun ConversationInspectorMessage.notificationId(): String = logicalMessageId?.takeIf(String::isNotBlank) ?: id
