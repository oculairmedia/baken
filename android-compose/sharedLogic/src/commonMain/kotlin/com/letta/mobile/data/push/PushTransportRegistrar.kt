package com.letta.mobile.data.push

/** OS operations behind the shared registration lifecycle. */
interface PushTransportRegistrar {
    fun availableDistributors(): List<PushDistributorInfo>
    fun defaultDistributorId(): String?
    fun register(distributorId: String, vapidPublicKey: String, instance: String)
    fun unregister(instance: String)
}

/** Chooses an available preference, then a system/external distributor, then embedded FCM. */
fun selectPushDistributor(
    available: List<PushDistributorInfo>,
    preferred: String?,
    systemDefault: String?,
): PushDistributorInfo? =
    available.firstOrNull { it.id == preferred }
        ?: available.firstOrNull { it.id == systemDefault && !it.isEmbeddedFcm }
        ?: available.firstOrNull { !it.isEmbeddedFcm }
        ?: available.firstOrNull { it.isEmbeddedFcm }
