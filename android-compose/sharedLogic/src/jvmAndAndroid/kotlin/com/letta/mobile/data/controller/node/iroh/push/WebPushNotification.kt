package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.feed.JournalKey
import com.letta.mobile.data.controller.node.iroh.feed.reply.SettledJournalReply
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.IdFormats
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.runtime.PendingApprovalDetails
import com.letta.mobile.data.runtime.TurnRuntimeKey
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** One bounded card and the policy needed to deliver it. */
internal class WebPushNotification private constructor(
    val card: WebPushCard,
    val ttlSeconds: Int,
    val topic: String?,
    val approval: PushApprovalToken? = null,
) {
    companion object {
        fun reply(key: JournalKey, summary: SettledJournalReply) = WebPushNotification(
            card = WebPushCard.TurnReply(
                agentId = key.agentId.value,
                conversationId = key.notificationConversation(),
                messageId = summary.messageId,
                runId = summary.runId,
                preview = summary.preview,
            ),
            ttlSeconds = 1.days.inWholeSeconds.toInt(),
            topic = null,
        )

        fun approval(runtime: TurnRuntimeKey, details: PendingApprovalDetails): WebPushNotification? {
            if (runtime.agentId.isBlank() || runtime.conversationId.isBlank() || details.approvalId.isBlank()) return null
            val key = JournalKey.of(AgentId(runtime.agentId), ConversationId(runtime.conversationId))
            if (key.agentId.value != runtime.agentId) return null
            val conversation = key.notificationConversation()
            return WebPushNotification(
                card = WebPushCard.ApprovalNeeded(
                    agentId = key.agentId.value,
                    conversationId = conversation,
                    requestId = details.approvalId,
                    toolName = details.toolName,
                ),
                ttlSeconds = 1.hours.inWholeSeconds.toInt(),
                topic = approvalTopic(key.agentId.value, conversation),
                approval = PushApprovalToken(runtime, details.approvalId),
            )
        }
    }
}

internal data class PushApprovalToken(val runtime: TurnRuntimeKey, val approvalId: String)

private fun JournalKey.notificationConversation(): String =
    if (conversationId.value == IdFormats.DEFAULT_CONVERSATION_ID) {
        IdFormats.defaultConversationIdFor(agentId.value)
    } else {
        conversationId.value
    }

private fun approvalTopic(agentId: String, conversationId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("$agentId\u0000$conversationId".encodeToByteArray())
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.copyOf(TOPIC_HASH_BYTES))
}

// 16 bytes encode as 22 URL-safe characters, below RFC 8030's 32-character limit.
private const val TOPIC_HASH_BYTES = 16
