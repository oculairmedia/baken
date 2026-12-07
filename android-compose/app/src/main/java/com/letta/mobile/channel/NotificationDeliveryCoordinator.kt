package com.letta.mobile.channel

import com.letta.mobile.util.attr
import com.letta.mobile.util.TelemetryValue
import com.letta.mobile.data.channel.CurrentConversationTracker
import com.letta.mobile.data.channel.NotificationCandidatePhase
import com.letta.mobile.data.channel.NotificationCandidateSource
import com.letta.mobile.data.channel.NotificationDeferralReason
import com.letta.mobile.data.channel.NotificationDelivery
import com.letta.mobile.data.channel.NotificationDeliveryCandidate
import com.letta.mobile.data.channel.NotificationDeliveryDecision
import com.letta.mobile.data.channel.NotificationSuppressionReason
import com.letta.mobile.data.notify.NotificationHost
import com.letta.mobile.data.notify.notificationKeyOnHost
import com.letta.mobile.data.notify.AttentionPrefsRepository
import com.letta.mobile.util.Telemetry
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-scoped owner for deciding whether candidate chat events should become
 * Android notifications.
 *
 * Producers submit candidates from their transport-specific layer instead of
 * publishing directly. The coordinator owns shared delivery policy: foreground
 * suppression, notification-reply stream suppression, duplicate suppression,
 * streaming preview gating, publisher invocation, and heartbeat dedupe state.
 *

 * - [NotificationCandidateSource.TimelineIngestion] delivers settled timeline/SSE messages.

 * - [NotificationCandidateSource.NotificationReplyStream] is a response caused
 *   by a notification RemoteInput reply.
 * - [NotificationCandidateSource.HeartbeatFallback] is the periodic polling
 *   fallback. Producers bound to the same host share its duplicate history.
 */
@Singleton
class NotificationDeliveryCoordinator @Inject constructor(
    private val currentConversationTracker: CurrentConversationTracker,
    private val syncStateStore: IChannelSyncStateStore,
    private val publisher: IChannelNotificationPublisher,
    private val attentionPrefs: AttentionPrefsRepository,
) : NotificationDelivery {
    @Synchronized
    override fun submit(candidate: NotificationDeliveryCandidate): NotificationDeliveryDecision {
        val notificationId = candidate.notificationIdentity ?: return candidate.suppressed(NotificationSuppressionReason.MissingIdentity)

        val previewText = NotificationContentSanitizer.sanitizePreview(candidate.previewText)

        candidate.preflight(notificationId, previewText.fallbackApplied)?.let { return it }

        val host = candidate.hostId?.let(::NotificationHost)
        val conversationKey = ChannelSyncKey(notificationKeyOnHost(candidate.conversationId, host))
        if (syncStateStore.wasNotified(conversationKey, notificationId)) {
            return candidate.suppressed(NotificationSuppressionReason.DuplicateNotification, notificationId)
        }

        val published = publisher.publish(candidate.toChannelNotification(notificationId, previewText.text))
        return if (published) {
            syncStateStore.setLastNotifiedMessageId(conversationKey, notificationId)
            candidate.published(notificationId)
        } else candidate.suppressed(NotificationSuppressionReason.PublishRejected, notificationId)
    }

    private fun NotificationDeliveryCandidate.preflight(notificationId: String, fallbackPreview: Boolean): NotificationDeliveryDecision? =
        when {
            fallbackPreview && awaitsFinal -> deferred(NotificationDeferralReason.AwaitingFinalPreview, notificationId)
            attentionPrefs.prefs.value.isMuted(agentId) -> suppressed(NotificationSuppressionReason.MutedAgent, notificationId)
            currentConversationTracker.current == conversationId ->
                suppressed(NotificationSuppressionReason.ForegroundConversation, notificationId)
            awaitsFinal -> deferred(NotificationDeferralReason.AwaitingFinalPreview, notificationId)
            else -> null
        }

    private fun NotificationDeliveryCandidate.published(notificationId: String): NotificationDeliveryDecision.Published {
        Telemetry.event(
            "NotificationDelivery",
            "published",
            attrs = telemetryAttrs(notificationId),
        )
        return NotificationDeliveryDecision.Published(notificationId)
    }

    private fun NotificationDeliveryCandidate.deferred(
        reason: NotificationDeferralReason,
        notificationId: String?,
    ): NotificationDeliveryDecision.Deferred {
        Telemetry.event(
            "NotificationDelivery",
            "deferred",
            attrs = telemetryAttrs(notificationId) + arrayOf("reason" attr reason.name),
        )
        return NotificationDeliveryDecision.Deferred(reason)
    }

    private fun NotificationDeliveryCandidate.suppressed(
        reason: NotificationSuppressionReason,
        notificationId: String? = null,
    ): NotificationDeliveryDecision.Suppressed {
        Telemetry.event(
            "NotificationDelivery",
            "suppressed",
            attrs = telemetryAttrs(notificationId) + arrayOf("reason" attr reason.name),
        )
        return NotificationDeliveryDecision.Suppressed(reason)
    }

    /** Telemetry attributes, rendered as text so the list stays one concrete type. */
    private fun NotificationDeliveryCandidate.telemetryAttrs(notificationId: String?): Array<Pair<String, TelemetryValue>> {
        val sanitizedPreview = NotificationContentSanitizer.sanitizePreview(previewText)
        return arrayOf(
            "conversationId" attr conversationId,
            "notificationId" attr (notificationId ?: "<none>"),
            "messageIdPresent" attr (!messageId.isNullOrBlank()).toString(),
            "runIdPresent" attr (!runId.isNullOrBlank()).toString(),
            "source" attr source.name,
            "phase" attr phase.name,
            "isFinal" attr isFinal.toString(),
            "rawPreviewLength" attr previewText.length.toString(),
            "normalizedPreviewLength" attr sanitizedPreview.normalizedLength.toString(),
            "previewFallbackReason" attr sanitizedPreview.fallbackReason.name,
        )
    }

    private fun NotificationDeliveryCandidate.toChannelNotification(
        notificationId: String,
        previewText: String,
    ): ChannelNotification =
        ChannelNotification(
            agentId = agentId,
            agentName = agentName,
            conversationId = conversationId,
            conversationSummary = conversationSummary,
            messageId = notificationId,
            messagePreview = previewText,
            hostId = hostId,
        )
}

/** A partial or not-yet-final candidate: its preview can still change, so it waits. */
private val NotificationDeliveryCandidate.awaitsFinal: Boolean
    get() = phase == NotificationCandidatePhase.Partial || !isFinal
