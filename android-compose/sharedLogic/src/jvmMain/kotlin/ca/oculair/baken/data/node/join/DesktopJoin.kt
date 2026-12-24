package ca.oculair.baken.data.node.join

import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.enrollment.DesktopEnvelope
import ca.oculair.baken.data.node.core.enrollment.DesktopOffer
import ca.oculair.baken.data.node.core.enrollment.DesktopSessionEpoch
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.membership.EnrollmentRecord
import ca.oculair.baken.data.node.membership.EnrollmentResult
import ca.oculair.baken.data.node.membership.EnrollmentSession
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import java.nio.file.Path
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** First unmet gate for this agent and connection generation. Only READY is selectable. */
@Serializable
internal enum class DesktopReadiness {
    NOT_ADMITTED, NOT_LINKED, WRITER_UNAVAILABLE, NOT_CAUGHT_UP, RUNTIME_MISMATCH, PROVIDER_UNAVAILABLE, READY,
}

/** On an authenticated shell session: null cursor for join, committed add op for resume. */
@Serializable
internal data class DesktopClaim(val genesis: String, val binding: NodeCoreBinding, val cursor: String?)

/** Verified locally, never deserialized as authority. Loss invalidates the epoch permanently. */
internal data class DesktopGrant(
    val record: EnrollmentRecord,
    val chain: List<DesktopEnvelope>,
    val epoch: DesktopSessionEpoch,
)

/** Owner side. Existing pairing handles single-use redemption before reconcile. */
internal interface DesktopJoin {
    /** Reserve an empty slot only with explicit approval of both grants. */
    suspend fun invite(confirm: (DesktopOffer) -> Boolean): IrohPairingService.PairingInvite?

    /** Verify against current transport facts and persisted consent, never request metadata alone. */
    suspend fun reconcile(session: EnrollmentSession, claim: DesktopClaim): EnrollmentResult

    /** Explicit owner action against the exact old receipt; retain the revocation tombstone. */
    suspend fun retire(expected: EnrollmentRecord): EnrollmentResult

    /** Null whenever the pinned route is not live. */
    val grant: StateFlow<DesktopGrant?>
}

/** Private root and owned launch for one process generation. */
internal interface DesktopPlatform : LocalAppServerLauncher {
    /** Create or verify a canonical, owner-only root, rejecting reparse escapes. */
    fun privateRoot(path: Path): Path

    /** Fail unless the entire owned process tree is gone. */
    suspend fun stopOwned()
}

/** One fenced generation; closing a dirty root is not a successful seal. */
internal interface DesktopWriter {
    /** Provision once or reopen matching membership; never use the personal backend. */
    suspend fun open(grant: DesktopGrant, platform: DesktopPlatform)

    /** Fence turns and schedules, drain, stop children and seal only a clean generation. */
    suspend fun stop()
}

/** Pinned direct core endpoint, distinct from shell and loopback App Server. */
internal data class DesktopPeer(val core: CoreNodeId, val address: String, val port: Int)

/** One route generation, closed permanently on loss or replacement. */
internal interface DesktopLink : AutoCloseable {
    /** Authenticate both advertised direct UDP endpoints against the verified membership. */
    suspend fun connect(grant: DesktopGrant, local: DesktopPeer, remote: DesktopPeer)

    /** Observe current gates, not a durable authorization to move. */
    fun readiness(agent: AgentId): StateFlow<DesktopReadiness>
}
