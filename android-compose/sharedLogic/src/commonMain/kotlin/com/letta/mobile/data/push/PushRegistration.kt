package com.letta.mobile.data.push

import com.letta.mobile.data.model.IrohServerAddress
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
import com.letta.mobile.data.repository.api.ISettingsRepository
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

/** Resolves push host identity from a remote Iroh config, independent of its dial hints. */
fun LettaConfig.pushHost(): String? {
    if (mode != LettaConfig.Mode.SELF_HOSTED) return null
    return runCatching { IrohServerAddress.parse(serverUrl).endpointIdHex }.getOrNull()
}

/** The host must still be active and present among this device's saved configurations. */
fun ISettingsRepository.activePushHost(): String? =
    activeConfig.value?.pushHost()?.takeIf { active -> configs.value.any { it.pushHost() == active } }
