package com.letta.mobile.data.push

import kotlinx.serialization.Serializable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope

/** Notification transport availability for the current host. */
sealed interface PushTransportStatus {
    /** The current host's saved acknowledgement has not been read yet. */
    data object Resolving : PushTransportStatus
    data object Unconfigured : PushTransportStatus
    data object Registering : PushTransportStatus
    data class Active(val distributorName: String, val isEmbeddedFcm: Boolean) : PushTransportStatus
    data class HostUnsupported(val reason: String) : PushTransportStatus
    data class Unavailable(val reason: String) : PushTransportStatus
}

/** A system or embedded distributor available to the app. */
@Serializable
data class PushDistributorInfo(val id: String, val label: String, val isEmbeddedFcm: Boolean)

/** Settings-facing controls for the registered transport. */
interface PushTransport {
    val status: StateFlow<PushTransportStatus>
    fun syncNow()
    fun selectedDistributorId(): String?
    fun availableDistributors(): List<PushDistributorInfo>
    suspend fun selectDistributor(id: String)
    suspend fun setEnabled(enabled: Boolean)
}

/** Starts the push registration lifecycle in its host's process scope. */
fun interface PushTransportStartup {
    fun start(scope: CoroutineScope)
}
