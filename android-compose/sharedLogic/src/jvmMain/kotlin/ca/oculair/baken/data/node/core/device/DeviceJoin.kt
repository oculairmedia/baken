package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.data.node.info.NodeCoreBinding
import kotlinx.serialization.Serializable

internal val deviceRights = setOf("store", "node.replicate", "node.execute")

@Serializable
internal data class DevicePins(val shell: String, val core: String)

internal class JoinDenied(val outcome: String) : IllegalStateException(outcome)

/** One instance per host process. Carrier checks live session and inventory around every call. */
internal interface DeviceJoinHost {
    val joinSessions: JoinSessionOwner? get() = null
    fun offer(peer: DevicePins, approved: Boolean, rights: Set<String>): Long
    fun secret(generation: Long, authenticatedShell: String): String
    fun invalidateOffer(generation: Long, authenticatedShell: String)
    fun redeem(generation: Long, authenticatedShell: String, secret: String)
    fun resumeGeneration(authenticatedShell: String): Long
    fun pin(generation: Long, authenticatedShell: String, binding: NodeCoreBinding, rights: Set<String>)
    fun ensureAdd(generation: Long)
    fun commit(generation: Long): String
    fun received(generation: Long, authenticatedShell: String, rights: Set<String>)
}

/** On success send received. No persistent authorization: carrier owns disconnect and supersession. */
internal interface DeviceJoinDesktop {
    val pins: DevicePins
    fun binding(authenticatedShell: String): NodeCoreBinding
    fun accept(authenticatedShell: String, bootstrap: String)
}
