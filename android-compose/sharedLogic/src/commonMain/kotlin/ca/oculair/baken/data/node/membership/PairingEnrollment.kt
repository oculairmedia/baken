package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.info.NodeCoreBindingVerifier
import ca.oculair.baken.data.node.info.NodeInfo
import ca.oculair.baken.data.transport.identity.TransportPeerId

/** Current transport facts for one selected joiner, not fields claimed in a join request. */
internal data class EnrollmentSession(
    val endpoint: TransportPeerId,
    val info: NodeInfo,
    val version: Int?,
    val native: Boolean,
    val participating: Boolean,
    val unrestricted: Boolean,
    val agentScoped: Boolean,
)

/** Owner-approved receipt, persisted with the accepted invite. No pairing token. */
internal data class EnrollmentConsent(val genesis: String, val endpoint: TransportPeerId, val role: MemberRole)

internal data class AdmissionKey(val consent: EnrollmentConsent, val core: CoreNodeId)

/** Only after native verification of the signed chain, preset, current heads and live log. */
internal data class EnrollmentRecord(val key: AdmissionKey, val cursor: String, val state: MemberState)

internal enum class EnrollmentResult {
    DISABLED, UNSUPPORTED, RESTRICTED, CONSENT_REQUIRED, INVALID_PROOF, CONFLICT, PENDING, RETIRED, ACTIVE,
}

/**
 * Scoped to one durable device slot, not a lookup by the candidate key. The adapter owns
 * immediate route withdrawal on session loss, disable or revocation, even between attempts.
 */
internal interface EnrollmentPort {
    suspend fun previous(): EnrollmentRecord?

    /** Pin before signing. Idempotent owner add or bounded delta; null if no current verified answer. */
    suspend fun ensure(key: AdmissionKey, cursor: String?): EnrollmentRecord?

    /** Compare-and-set, including fresh authorization and heads. Retirements also withdraw the route. */
    suspend fun commit(previous: EnrollmentRecord?, verified: EnrollmentRecord): Boolean

    /** Recheck authority and committed slot at use, installing at most one approved route. */
    suspend fun routeIfCurrent(active: EnrollmentRecord): Boolean
}

/** One pairing-enrollment-v1 attempt. Never starts a runtime or changes transport permissions. */
internal class PairingEnrollment(private val verifier: NodeCoreBindingVerifier, private val port: EnrollmentPort) {
    suspend fun resume(session: EnrollmentSession, consent: EnrollmentConsent?): EnrollmentResult = when {
        !session.participating -> EnrollmentResult.DISABLED
        session.version != 1 || !session.native -> EnrollmentResult.UNSUPPORTED
        !session.unrestricted || session.agentScoped -> EnrollmentResult.RESTRICTED
        consent == null -> EnrollmentResult.CONSENT_REQUIRED
        consent.endpoint != session.endpoint || !canonical(consent.genesis) -> EnrollmentResult.CONFLICT
        else -> prove(session, consent)
    }

    private suspend fun prove(session: EnrollmentSession, consent: EnrollmentConsent): EnrollmentResult {
        val core = verifier.verifiedCoreNodeId(session.endpoint, session.info)
        if (core == null || core == session.endpoint.value) return EnrollmentResult.INVALID_PROOF
        val key = AdmissionKey(consent, CoreNodeId(core))
        val previous = port.previous()
        return when {
            previous == null -> reconcile(key, null)
            previous.key != key || !canonical(previous.cursor) -> EnrollmentResult.CONFLICT
            previous.state != MemberState.ACTIVE -> EnrollmentResult.RETIRED
            else -> reconcile(key, previous)
        }
    }

    private suspend fun reconcile(key: AdmissionKey, previous: EnrollmentRecord?): EnrollmentResult {
        val verified = port.ensure(key, previous?.cursor) ?: return EnrollmentResult.PENDING
        return when {
            verified.key != key || !canonical(verified.cursor) -> EnrollmentResult.CONFLICT
            !port.commit(previous, verified) -> EnrollmentResult.PENDING
            verified.state != MemberState.ACTIVE -> EnrollmentResult.RETIRED
            port.routeIfCurrent(verified) -> EnrollmentResult.ACTIVE
            else -> EnrollmentResult.PENDING
        }
    }

    private fun canonical(id: String) = id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }
}
