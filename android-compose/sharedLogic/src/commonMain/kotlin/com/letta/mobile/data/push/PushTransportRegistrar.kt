package com.letta.mobile.data.push

/** OS operations behind the shared registration lifecycle. */
interface PushTransportRegistrar {
    fun availableDistributors(): List<PushDistributorInfo>
    fun defaultDistributorId(): String?
    fun register(distributor: PushDistributorInfo, vapidPublicKey: String, instance: PushInstance)
    fun unregister(instance: PushInstance)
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
