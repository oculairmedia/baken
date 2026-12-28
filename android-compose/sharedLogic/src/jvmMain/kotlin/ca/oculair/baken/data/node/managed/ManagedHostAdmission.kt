package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JournalPhase
import ca.oculair.baken.data.node.core.device.snapshot
import ca.oculair.baken.data.node.core.enrollment.DesktopAuthority
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Host ownership is local; a Desktop receipt never grants or renews it. */
internal class ManagedHostAdmission(
    private val bound: ManagedRootSpec,
    private val owner: DevicePins,
    private val genesis: SignedMembershipOp,
    private val loadKey: () -> ByteArray?,
) : ManagedRootAdmission {
    val genesisId: String get() = genesis.opId
    private val used = AtomicBoolean()

    override fun <T : Any> acquire(spec: ManagedRootSpec, use: (String) -> T): T = current(spec) {
        check(used.compareAndSet(false, true)) { "Managed host admission already used" }
        use(genesisId)
    }

    override fun <T : Any> current(spec: ManagedRootSpec, use: (String) -> T): T {
        check(spec == bound && spec.identity == owner.core && spec.member == ManagedPairMember.HOST) {
            "Managed host admission does not match the root attempt"
        }
        return use(genesisId)
    }

    /** Called only after acquiring the root's exclusive OS lock. */
    fun verifyLocked(spec: ManagedRootSpec): JournalPhase {
        check(spec == bound)
        spec.membership.bufferedReader().use { file ->
            check(file.readLine() == genesisId && file.readLine() == genesis.envelope.toHexString()) {
                "Managed host bootstrap does not start with its signed genesis"
            }
        }
        val authority = DesktopAuthority(genesis, owner.core, loadKey)
        check(runBlocking(Dispatchers.IO) { authority.verify() }) { "Managed host key does not own the genesis" }
        val host = GenerationHost(spec.root, owner, genesis, loadKey, { 0L }, { null }) { _, _ ->
            error("Admission never publishes membership")
        }
        if (spec.mode == ManagedRootMode.PROVISION) host.initial.save(host.file)
        check(Files.isRegularFile(host.file.toPath(), NOFOLLOW_LINKS)) { "Managed host journal is missing" }
        return host.snapshot().phase
    }
}
