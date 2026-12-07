package com.letta.mobile.data.push

import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
import kotlinx.serialization.Serializable

/** One distributor instance is bound to one authenticated host and one VAPID key. */
@Serializable
class PushRegistration(
    val host: String,
    val instance: String,
    val vapid: String,
    val distributor: PushDistributorInfo,
    val endpoint: WebPushSubscriptionRequest? = null,
    val acknowledged: Boolean = false,
) {
    /** A changed endpoint is usable only after the host confirms the new subscription. */
    fun withEndpoint(next: WebPushSubscriptionRequest?): PushRegistration =
        PushRegistration(host, instance, vapid, distributor, next, acknowledged = false)

    /** Marks the current endpoint as accepted by the pinned host. */
    fun acknowledge(): PushRegistration =
        PushRegistration(host, instance, vapid, distributor, endpoint, acknowledged = true)

    /** Only the saved and confirmed instance is allowed to display notifications. */
    fun accepts(instance: String): Boolean = acknowledged && endpoint != null && this.instance == instance
}
