package com.letta.mobile.data.controller.node.iroh.push

import kotlinx.serialization.Serializable

/** Web Push delivery priority. */
enum class WebPushUrgency { VeryLow, Low, Normal, High }

/** Distributor response classified without disclosing the endpoint or payload. */
sealed interface WebPushSendResult {
    data object Delivered : WebPushSendResult
    data object SubscriptionExpired : WebPushSendResult

    /** [reason] is a fixed classification safe to emit without the endpoint or message. */
    data class TransientFailure(val statusCode: Int?, val reason: String) : WebPushSendResult
}

/** Owner-only persisted registration, bound to the pairing that created it. */
@Serializable
data class WebPushSubscription(
    val peerEndpointId: String,
    val endpointUrl: String,
    val p256dh: String,
    val auth: String,
    val deviceLabel: String? = null,
    val updatedAtMs: Long,
    val registrationId: String,
    val pairingGeneration: Long,
) {
    override fun toString(): String = "WebPushSubscription(redacted)"
}

/** Expiration, replacement behavior, and priority requested from the push distributor. */
data class WebPushDeliveryOptions(val ttlSeconds: Int, val topic: String?, val urgency: WebPushUrgency)

/** Delivers one encrypted card to a push subscription. */
fun interface WebPushSender {
    suspend fun send(
        subscription: WebPushSubscription,
        payload: ByteArray,
        options: WebPushDeliveryOptions,
    ): WebPushSendResult
}

/** The host's active push subscriptions. */
interface PushSubscriptionStore {
    fun get(peerEndpoint: String): WebPushSubscription?
    fun list(): List<WebPushSubscription>
    fun upsert(subscription: WebPushSubscription)
    fun delete(peerEndpoint: String): Boolean

    /** Removes only the exact enrollment that expired, not any concurrent replacement. */
    fun deleteIfCurrent(subscription: WebPushSubscription): Boolean
}
