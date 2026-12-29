package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.verifyDeviceChain
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JournalPhase
import ca.oculair.baken.data.node.core.device.snapshot
import ca.oculair.baken.data.node.core.enrollment.DesktopSlot
import java.io.File

internal sealed interface ManagedSlotInventory {
    data object Empty : ManagedSlotInventory
    data object Known : ManagedSlotInventory
    data class Legacy(val peer: DevicePins, val add: SignedMembershipOp) : ManagedSlotInventory
    data class Refused(val reason: String) : ManagedSlotInventory
}

/** Inspect before offering, under the same slot exclusion used for offer and import. */
internal suspend fun inspectManagedSlot(
    core: ManagedJoinCore,
    host: GenerationHost,
    pair: File,
): ManagedSlotInventory {
    val journal = host.snapshot()
    val head = core.heads().singleOrNull() ?: return refused("Expected one membership head")
    val members = core.activeMembers()
    if (journal.owner.core !in members) return refused("Host is not an active member")
    val others = members - journal.owner.core
    val result = when (others.size) {
        0 -> if (head == journal.head || head == journal.previous) ManagedSlotInventory.Empty
            else refused("Live membership does not match the slot journal")
        1 -> when {
            others.single() == journal.peer?.core && journal.phase in memberPhases &&
                (head == journal.head || head == journal.previous) -> ManagedSlotInventory.Known
            journal != host.initial -> refused("Live member does not match the slot journal")
            else -> legacy(pair, journal.owner, journal.head, head, others.single(), core.ops())
        }
        else -> refused("More than one active member besides the host")
    }
    return if (core.heads().singleOrNull() == head) result else refused("Membership changed during inventory")
}

private val memberPhases = setOf(JournalPhase.ADDED, JournalPhase.COMMITTED, JournalPhase.LEGACY,
    JournalPhase.CANCEL_ADD, JournalPhase.DRAINING, JournalPhase.RETIRING, JournalPhase.REVOKE)

private fun refused(reason: String) = ManagedSlotInventory.Refused(reason)

private fun legacy(
    pair: File, owner: DevicePins, genesis: String, head: String, member: String, ops: List<SignedMembershipOp>,
): ManagedSlotInventory {
    val record = runCatching { readLegacyPins(pair, genesis, head, member) }.getOrNull()
        ?: return refused("No verified legacy receipt and pairing for the active member")
    val origin = ops.singleOrNull { it.opId == genesis } ?: return refused("Missing live genesis")
    val add = ops.singleOrNull { it.opId == head } ?: return refused("Missing live legacy add")
    return verifyLegacy(owner, genesis, member, record, origin, add)
}

private fun verifyLegacy(
    owner: DevicePins, genesis: String, member: String, record: Pair<String, String>,
    origin: SignedMembershipOp, add: SignedMembershipOp,
): ManagedSlotInventory {
    if (record.second != add.envelope.toHexString()) return refused("Legacy receipt differs from live add")
    val verified = runCatching {
        verifyDeviceChain(genesis, owner.core, member, false, true, listOf(origin.envelope, add.envelope))
    }.getOrNull()
    val pins = DevicePins(record.first, member)
    val ids = setOf(owner.shell, owner.core, pins.shell, pins.core)
    if (verified != add.opId || ids.size != 4 || ids.any { !it.matches(Regex("[0-9a-f]{64}")) }) {
        return refused("Legacy chain or device identities could not be verified")
    }
    return ManagedSlotInventory.Legacy(pins, add)
}

private fun readLegacyPins(pair: File, genesis: String, head: String, member: String): Pair<String, String> {
    val receipt = DesktopSlot(pair).load()
    require(receipt.committed && !receipt.retired && receipt.revoke == null)
    require(receipt.genesis == genesis && receipt.core == member)
    val add = requireNotNull(receipt.add)
    require(add.id == head)
    val shell = requireNotNull(receipt.endpoint)
    val grant = requireNotNull(FilePairedPeerStore(pair.resolve("peers.json").toPath()).get(shell))
    require(grant.pairedAtMs == receipt.pairedAt && grant.agentIds == null)
    require(IrohPeerCapabilities.ADMIN_FULL in grant.capabilities)
    return shell to add.hex
}
