package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipHeadInsert
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.demand
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

internal interface ManagedJoinCore {
    suspend fun heads(): List<String>
    suspend fun ops(): List<SignedMembershipOp>
    suspend fun activeMembers(): Set<String>

    /** A mismatch, including multiple heads, must leave native membership unchanged. */
    suspend fun publishIfHead(expected: String, op: SignedMembershipOp)
}

internal class ManagedJoinHandle(private val node: CoreNodeHandle) : ManagedJoinCore {
    override suspend fun heads() = node.membershipHeads()
    override suspend fun ops() = node.membershipOps()
    override suspend fun activeMembers() = node.membership().members
        .filter { it.status == MemberStatus.ACTIVE }.map { it.nodeId }.toSet()

    override suspend fun publishIfHead(expected: String, op: SignedMembershipOp) {
        demand(node.addMembershipOpAtHead(expected, op.envelope) != MembershipHeadInsert.CONFLICT)
    }
}

/** Keep only a key loader, and use one host per exclusively owned root. */
internal class ManagedJoinMembership(
    private val core: ManagedJoinCore,
    private val owner: DevicePins,
    private val genesisId: String,
    private val signer: () -> ByteArray?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun openGenerationHost(root: File): GenerationHost {
        val genesis = offCore { core.ops().singleOrNull { it.opId == genesisId } }
        demand(genesis != null, "INVALID_CHAIN")
        return GenerationHost(root, owner, checkNotNull(genesis), { offCore { signer() } }, clock, ::head, ::publish)
    }

    private fun head(): String = offCore { core.heads().requireSingleHead() }

    private fun publish(expected: String, op: SignedMembershipOp): Unit = offCore {
        demand(core.heads().requireSingleHead() == expected)
        core.publishIfHead(expected, op)
    }
}

internal fun List<String>.requireSingleHead(): String = singleOrNull()
    ?: throw ca.oculair.baken.data.node.core.device.JoinDenied("CONFLICT")

// No inherited coroutine context: a native callback may be occupying the caller's dispatcher.
private fun <T> offCore(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
