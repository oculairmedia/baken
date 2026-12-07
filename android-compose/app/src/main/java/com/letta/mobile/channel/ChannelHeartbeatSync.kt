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
        val allConversationsRepository = read.conversations
        val agentRepository = read.agents
        // Reuse the session's conversation cache, refreshing only when stale.
        val conversations = if (allConversationsRepository.hasFreshConversations(maxAgeMs = 60_000)) {
            allConversationsRepository.conversations.value
        } else {
            val refreshed = runCatching { allConversationsRepository.refresh() }
            if (refreshed.isFailure) {
                return ListenableWorker.Result.retry()
            }
            allConversationsRepository.conversations.value
        }
        if (conversations.isEmpty()) {
            return ListenableWorker.Result.success()
        }

        // Wire diet (letta-mobile-hxxlz): the heartbeat only needs id→name to
        // label notifications, so pull the slim `{id, name, description}`
        // projection instead of refreshAgents()'s full agents payload
        // (~9.6MB every 15 minutes). Full-object consumers keep their own
        // fat refresh paths; on slim failure fall back to whatever full
        // agents are already cached.
        val agentNames = runCatching { agentRepository.listAgentSummaries() }
            .map { summaries -> summaries.associate { it.id.value to it.name } }
            .getOrElse { agentRepository.agents.value.associate { it.id.value to it.name } }

        for (conversation in conversations) {
            if (!read.isCurrent()) break
            processConversation(read, conversation, agentNames[conversation.agentId.value].orEmpty())
        }

        return ListenableWorker.Result.success()
    }

    private suspend fun processConversation(
        read: HeartbeatReads,
        conversation: Conversation,
        agentName: String,
    ) {
        val lastActivityAt = conversation.lastMessageAt ?: conversation.updatedAt ?: conversation.createdAt ?: return
        val conversationId = conversation.id.value
        val conversationKey = notificationKeyOnHost(conversationId, read.hostId)
        val previousProcessedAt = syncStateStore.getProcessedLastActivityAt(conversationKey)
        if (previousProcessedAt == lastActivityAt) {
            return
        }

        val scan = try {
            scanForLatestNotifiable(read.messages, conversation.id, previousProcessedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }

        if (!read.isCurrent()) return
        if (previousProcessedAt == null) {
            syncStateStore.setProcessedLastActivityAt(conversationKey, lastActivityAt)
            scan.latestNotifiable?.notificationId()?.let { syncStateStore.setLastNotifiedMessageId(conversationKey, it) }
            return
        }

        scan.latestNotifiable?.let { latestNotifiable ->
            notificationDeliveryCoordinator.submit(
                NotificationDeliveryCandidate(
                    conversationId = conversationId,
                    agentId = conversation.agentId.value,
                    agentName = agentName,
                    conversationSummary = conversation.summary,
                    messageId = latestNotifiable.notificationId(),
                    runId = latestNotifiable.runId,
                    source = NotificationCandidateSource.HeartbeatFallback,
                    phase = NotificationCandidatePhase.Settled,
                    previewText = latestNotifiable.summary,
                    isFinal = true,
                    hostId = read.hostId,
                ),
            )
        }

        // Only advance the baseline once the scan has actually settled the
        // unprocessed gap; a capped scan that found nothing may still have a
        // notifiable buried under deeper chatter, and jumping the baseline
        // over it would skip that message permanently (the next heartbeat
        // retries instead).
        if (scan.latestNotifiable != null || scan.coveredGap) {
            syncStateStore.setProcessedLastActivityAt(conversationKey, lastActivityAt)
        }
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
