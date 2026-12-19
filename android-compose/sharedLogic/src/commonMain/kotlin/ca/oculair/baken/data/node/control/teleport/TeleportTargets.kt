package ca.oculair.baken.data.node.control.teleport

import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.teleport.TeleportProbe
import ca.oculair.baken.data.teleport.TeleportProbeResponse
import ca.oculair.baken.data.teleport.TeleportRuntimeScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@Serializable
internal data class TeleportTargetsRequest(
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String,
)

@Serializable
internal data class TeleportTargetsResult(val targets: List<TeleportTargetRow>)

@Serializable
internal data class TeleportTargetRow(
    @SerialName("device_id") val deviceId: String,
    @SerialName("connection_name") val connectionName: String?,
    val reachable: Boolean,
    val probe: TeleportTargetAnswer?,
)

@Serializable
internal data class TeleportTargetAnswer(
    val supported: Boolean,
    @SerialName("drains_accepted_inputs") val drainsAcceptedInputs: Boolean,
    @SerialName("idempotent_continuation") val idempotentContinuation: Boolean,
    @SerialName("transfers_terminal_consumers") val transfersTerminalConsumers: Boolean,
)

/** A lookup of existing authenticated sessions only. Never dial a route supplied by a caller.
 * Return the same instance for the session's lifetime and retire it on every disconnect or reauthentication.
 */
internal fun interface TeleportProbeSessions {
    fun current(constellation: String, device: CoreNodeId): TeleportProbeSession?
}

internal interface TeleportProbeSession {
    /** Identity proved by the carrier, independent of the device requested from the lookup. */
    val authenticatedDevice: CoreNodeId

    /** True only for a route that can accept a remote transfer. A loopback-only executor cannot promise this. */
    val remoteRoute: Boolean

    /** Return transport failures in the result and propagate coroutine cancellation. */
    suspend fun probe(request: TeleportProbe): Result<TeleportProbeResponse>
}

/** Snapshot from the verified core view. A pending invite, an address and an unverified join confer no eligibility. */
internal data class TeleportTargetScope(
    val roster: ConstellationRoster,
    val heads: Set<String>,
    val epochN: ULong,
    val epochClaimant: String,
) {
    fun eligible(): List<ConstellationMember> = roster.members.filter { member ->
        member.id != roster.self && member.state == MemberState.ACTIVE && NODE_ID.matches(member.id.hex) &&
            "node.execute" in member.capabilities && "store" in member.capabilities
    }.sortedBy { it.id.hex }

    fun valid(): Boolean {
        val holder = roster.members.singleOrNull { it.id == roster.self }
        val distinct = roster.members.map { it.id }.distinct().size == roster.members.size
        return distinct && roster.constellation.isNotBlank() && NODE_ID.matches(roster.self.hex) &&
            holder?.state == MemberState.ACTIVE
    }

    private companion object {
        val NODE_ID = Regex("[0-9a-f]{64}")
    }
}

private data class ObservedProbe(val session: TeleportProbeSession, val answer: TeleportTargetAnswer) {
    fun answerFor(current: TeleportProbeSession, device: CoreNodeId): TeleportTargetAnswer? {
        if (current !== session || current.authenticatedDevice != device) return null
        if (answer.supported && !current.remoteRoute) return null
        return answer
    }
}

/** Each probe belongs to this request and this exact authenticated session. Never cache a result between calls. */
internal suspend fun TeleportTargetScope.discover(
    request: TeleportTargetsRequest,
    sessions: TeleportProbeSessions?,
    recheck: suspend () -> Unit,
): TeleportTargetsResult {
    val candidates = eligible()
    val runtime = TeleportRuntimeScope(request.agentId, request.conversationId)
    val answers = mutableMapOf<CoreNodeId, ObservedProbe>()
    for (member in candidates) {
        val session = sessions?.current(roster.constellation, member.id)
            ?.takeIf { it.authenticatedDevice == member.id } ?: continue
        val answer = session.readAnswer(runtime)
        recheck()
        if (answer != null) answers[member.id] = ObservedProbe(session, answer)
    }
    recheck()
    return TeleportTargetsResult(candidates.map { member ->
        val answer = answers[member.id]?.let { observation ->
            val session = sessions?.current(roster.constellation, member.id) ?: return@let null
            observation.answerFor(session, member.id)
        }
        TeleportTargetRow(member.id.hex, member.name, answer != null, answer)
    })
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private suspend fun TeleportProbeSession.readAnswer(runtime: TeleportRuntimeScope): TeleportTargetAnswer? {
    val request = TeleportProbe(Uuid.random().toString(), runtime)
    val response = withTimeoutOrNull(2.seconds) {
        probe(request).getOrElse { failure ->
            if (failure is CancellationException) throw failure
            null
        }
    } ?: return null
    if (response.requestId != request.requestId || response.runtime != runtime) return null
    if (!acceptsClaims(response)) return null
    return TeleportTargetAnswer(
        response.supported, response.drainsAcceptedInputs,
        response.idempotentContinuation, response.transfersTerminalConsumers,
    )
}

private fun TeleportProbeSession.acceptsClaims(response: TeleportProbeResponse): Boolean {
    if (response.supported) return remoteRoute
    val claims = response.drainsAcceptedInputs || response.idempotentContinuation || response.transfersTerminalConsumers
    return !claims
}
