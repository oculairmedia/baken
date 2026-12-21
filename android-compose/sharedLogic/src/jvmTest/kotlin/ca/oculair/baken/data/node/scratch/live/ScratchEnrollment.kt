package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.FilePairingInviteStore
import ca.oculair.baken.data.controller.node.iroh.PairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.node.core.CoreGenesisFile
import ca.oculair.baken.data.node.core.enrollment.DesktopAuthority
import ca.oculair.baken.data.node.core.enrollment.DesktopEnrollment
import ca.oculair.baken.data.node.core.enrollment.DesktopSlot
import ca.oculair.baken.data.node.membership.EnrollmentResult
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.core.enrollment.preStartBinding
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.release
import computer.iroh.Connection
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Only for a fresh two-worker trial. Keep the approved connection alive while the workers run. */
internal class ScratchEnrollment(private val root: File, private val host: Member, val desktop: Member) {
    private val routes = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val slot = DesktopSlot(root)
    private lateinit var enrollment: DesktopEnrollment
    lateinit var pairing: IrohPairingService
    lateinit var authority: DesktopAuthority
    private val ownerGenesis = CoreGenesisFile(root)
    private var enabled = true
    var signerAvailable = true
    @Volatile var withdrawals = 0
        private set

    suspend fun prepare(): ByteArray {
        val owner = host.prepare()
        val target = desktop.prepare()
        val genesis = ownerGenesis.loadOrCreate {
            signGenesisOp(owner, GenesisRequest("Host", "scratch", ByteArray(16).also(SecureRandom()::nextBytes), 0uL))
        }
        authority = DesktopAuthority(genesis, host.id, { owner.takeIf { signerAvailable } })
        return target
    }

    suspend fun pair(runWorkers: suspend () -> Unit) {
        val target = prepare()
        session { connection ->
            open().use { first ->
                check(first.invite { false } == null && pairing.listInvites().isEmpty())
                val invite = checkNotNull(first.invite { offer ->
                    offer.role == MemberRole.DESKTOP && "node.execute" in offer.capabilities &&
                        offer.transport == setOf(IrohPeerCapabilities.ADMIN_FULL)
                })
                check(first.redeem(connection, invite.secret))
                check(!first.redeem(connection, invite.secret))
                check(!root.resolve("receipt.json").readText().contains(invite.secret))
                check(!root.resolve("membership").exists() && slot.load().core == null)
            }
        }
        val proof = preStartBinding(desktop.shell, target)
        session { connection ->
            enrollment = open()
            enabled = false
            check(enrollment.resume(connection, proof) == EnrollmentResult.DISABLED)
            enabled = true
            check(enrollment.resume(connection, proof.copy(coreNodeId = host.id)) == EnrollmentResult.INVALID_PROOF)
            check(slot.load().core == null)
            signerAvailable = false
            check(enrollment.resume(connection, proof) == EnrollmentResult.PENDING)
            signerAvailable = true
            check(enrollment.resume(connection, proof) == EnrollmentResult.ACTIVE)
            val accepted = slot.load()
            check(accepted.committed && accepted.core == desktop.id)
            check(enrollment.resume(connection, proof) == EnrollmentResult.ACTIVE)
            check(slot.load() == accepted)
            try {
                runWorkers()
            } finally {
                enrollment.close()
            }
        }
    }

    fun requireRoute() = check(enrollment.permits(desktop.id))

    suspend fun revokeAndReconnect() {
        val endpoint = checkNotNull(slot.load().endpoint)
        check(pairing.revoke(endpoint))
        check(!enrollment.permits(desktop.id) && desktop.stopped() && host.stopped())
        val receipt = slot.load()
        check(receipt.retired && receipt.revoke != null && authority.verify(receipt))
        enrollment.close()
        session { connection ->
            open().use { next ->
                val proof = preStartBinding(desktop.shell, desktop.coreKey())
                check(next.resume(connection, proof) == EnrollmentResult.RESTRICTED)
                check(!next.permits(desktop.id))
            }
        }
    }

    val peers = FilePairedPeerStore(root.resolve("peers.json").toPath())

    fun open(store: PairedPeerStore = peers): DesktopEnrollment {
        pairing = IrohPairingService(
            store,
            FilePairingInviteStore(root.resolve("invites.json").toPath()),
        )
        return DesktopEnrollment(pairing, slot, authority, { enabled }, routes) {
            withdrawals++
            desktop.withdraw()
            host.withdraw()
        }
    }

    fun stop() {
        enabled = false
        routes.cancel()
    }

    suspend fun session(block: suspend (Connection) -> Unit) = coroutineScope {
        val protocol = "scratch-local".encodeToByteArray()
        val server = bindLoopbackEndpoint(listOf(protocol), host.shell)
        try {
            val joiner = bindLoopbackEndpoint(secretKey = desktop.shell)
            try {
                val incoming = async { checkNotNull(server.acceptNext()).accept().connect() }
                joiner.connect(server.addr(), protocol).use { incoming.await().use { block(it) } }
            } finally {
                joiner.release()
            }
        } finally {
            server.release()
        }
    }
}
