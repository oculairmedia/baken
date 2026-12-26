package ca.oculair.baken.data.push.wire

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Paired host enrollment methods for the Web Push notification capability. */
object WebPushWire {
    const val CAPABILITY = "push_notifications_v1"
    const val CONFIG_GET = "push.config.get"
    const val SUBSCRIPTION_SET = "push.subscription.set"
    const val SUBSCRIPTION_DELETE = "push.subscription.delete"
    val METHODS: Set<String> = setOf(CONFIG_GET, SUBSCRIPTION_SET, SUBSCRIPTION_DELETE)
}

/** Configuration needed by a paired client to register with a distributor. */
@Serializable
data class WebPushConfigResponse(val vapidPublicKey: String, val supported: Boolean)

/** The endpoint and key material supplied by the distributor. Peer identity is never a field. */
@Serializable
data class WebPushSubscriptionRequest(
    val endpointUrl: String,
    val p256dh: String,
    val auth: String,
    val deviceLabel: String? = null,
) {
    override fun toString(): String = "WebPushSubscriptionRequest(redacted)"
}

/** The versioned, encrypted notification payload delivered by the distributor. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
sealed interface WebPushCard {
    val v: Int
    val agentId: String
    val agentName: String?
    val conversationId: String

    @Serializable
    @SerialName("turn_reply")
    data class TurnReply(
        @EncodeDefault override val v: Int = 1,
        override val agentId: String,
        override val agentName: String? = null,
        override val conversationId: String,
        val conversationSummary: String? = null,
        val messageId: String,
        val runId: String? = null,
        val preview: String,
    ) : WebPushCard {
        override fun toString(): String = "WebPushCard.TurnReply(redacted)"
    }

    @Serializable
    @SerialName("approval_needed")
    data class ApprovalNeeded(
        @EncodeDefault override val v: Int = 1,
        override val agentId: String,
        override val agentName: String? = null,
        override val conversationId: String,
        val requestId: String,
        val toolName: String? = null,
    ) : WebPushCard {
        override fun toString(): String = "WebPushCard.ApprovalNeeded(redacted)"
    }
}

/** Bounds UTF-8 preview bytes while leaving space for the other card fields. */
internal object WebPushCardBudget {
    fun fitPreview(raw: String, maxUtf8Bytes: Int = 512): String {
        require(maxUtf8Bytes >= 0)
        if (raw.encodeToByteArray().size <= maxUtf8Bytes) return raw
        if (maxUtf8Bytes < ELLIPSIS_BYTES) return ""
        val limit = maxUtf8Bytes - ELLIPSIS_BYTES
        var used = 0
        var end = 0
        while (end < raw.length) {
            val width = if (raw[end].isHighSurrogate() && raw.getOrNull(end + 1)?.isLowSurrogate() == true) 2 else 1
            val bytes = raw.substring(end, end + width).encodeToByteArray().size
            if (used + bytes > limit) break
            used += bytes
            end += width
        }
        return raw.substring(0, end) + "…"
    }

    private const val ELLIPSIS_BYTES = 3
}
