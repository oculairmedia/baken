package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.core.CoreGenesisFile
import ca.oculair.baken.data.node.core.forCoreEndpoint

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.node.core.enrollment.DesktopAuthority
import ca.oculair.baken.data.node.core.enrollment.DesktopEnrollment
import ca.oculair.baken.data.node.core.enrollment.DesktopSlot
import ca.oculair.baken.data.node.core.enrollment.preStartBinding
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.membership.EnrollmentResult
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private val firstAlpn get() = "baken/managed-first/1".encodeToByteArray()
private val privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
private const val FRAME = 1024
// Pin the actual offer to the permissions printed by the packaged consent protocol.
private val displayedMembership = "ui catalog catalog.write approve store node.replicate node.execute node.takeover".split(' ').toSet()

/** Explicit first enrollment only. The trusted installer confirms both grants before invocation. */
public suspend fun enrollManagedHost(parent: File, expectedShell: String, publish: (String) -> Unit): Unit = coroutineScope {
    require(expectedShell.matches(Regex("[0-9a-f]{64}")))
    val pair = Files.createDirectory(parent.toPath().resolve("managed-pair"), privateMode).toFile()
    val host = Files.createDirectory(pair.toPath().resolve("host"), privateMode)
    val shell = FileIrohSecretKeyStore(host.resolve("shell.key").toString())
    val key = shell.forCoreEndpoint(true).loadOrCreate()
    val owner = nodeIdOfSecretKey(key)
    val genesis = CoreGenesisFile(pair).loadOrCreate {
        signGenesisOp(key, GenesisRequest("Host", "managed", ByteArray(16).also(SecureRandom()::nextBytes), 0uL))
    }
    val authority = DesktopAuthority(genesis, owner, { key })
    val pairing = IrohPairingService(FilePairedPeerStore(pair.resolve("peers.json").toPath()))
    val endpoint = bindManagedLoopback(listOf(firstAlpn), shell.loadOrCreate())
    try {
        // Advertised interface candidates need not be the loopback socket we bound.
        val sockets = endpoint.boundSockets().filter { it.matches(Regex("127[.]0[.]0[.]1:[0-9]+")) }
        check(sockets.isNotEmpty())
        EndpointAddr(endpoint.addr().id(), null, sockets).use { local ->
            publish(EndpointTicket.fromAddr(local).toString())
        }
        withTimeout(30_000L) {
            checkNotNull(endpoint.acceptNext()).accept().connect().use { connection ->
                check(connection.remoteId().use(IrohDiagnostics::endpointIdHex) == expectedShell)
                DesktopEnrollment(pairing, DesktopSlot(pair), authority, { true }, this) {}.use { enrollment ->
                    val invite = checkNotNull(enrollment.invite { offer ->
                        offer.role == MemberRole.DESKTOP && offer.capabilities == displayedMembership &&
                            offer.transport == setOf("admin.full")
                    })
                    connection.openBi().use { stream ->
                        IrohFrameCodec.write(stream.send(), invite.secret, FRAME)
                        val fields = checkNotNull(IrohFrameCodec.readOne(stream.recv(), FRAME, FRAME, FRAME)).split(' ')
                        check(fields.size == 3 && enrollment.redeem(connection, fields[0]))
                        check(enrollment.resume(connection, NodeCoreBinding(fields[1], fields[2])) == EnrollmentResult.ACTIVE)
                        check(enrollment.permits(fields[1]))
                        IrohFrameCodec.write(stream.send(), "committed", FRAME)
                        check(IrohFrameCodec.readOne(stream.recv(), FRAME, FRAME, FRAME) == "received")
                        publish("managed-enrolled $owner ${fields[1]}")
                    }
                }
            }
        }
    } finally { withContext(NonCancellable) { endpoint.releaseManagedLoopback() } }
}

/** The Desktop signs only with its own newly created key, on the carrier selected by the private installer. */
public suspend fun enrollManagedDesktop(parent: File, ticketFor: (String) -> String): Unit {
    val dir = Files.createDirectory(parent.toPath().resolve("managed-desktop"), privateMode)
    val shell = FileIrohSecretKeyStore(dir.resolve("shell.key").toString())
    val seed = shell.loadOrCreate()
    val proof = preStartBinding(seed, shell.forCoreEndpoint(true).loadOrCreate())
    val addr = EndpointTicket.fromString(ticketFor(nodeIdOfSecretKey(seed))).endpointAddr()
    val direct = addr.directAddresses()
    check(addr.relayUrl() == null && direct.isNotEmpty() && direct.all { it.matches(Regex("127[.]0[.]0[.]1:[0-9]+")) })
    val endpoint = bindManagedLoopback(secretKey = seed)
    try {
        withTimeout(30_000L) {
            endpoint.connect(addr, firstAlpn).use { connection ->
                connection.acceptBi().use { stream ->
                    val secret = checkNotNull(IrohFrameCodec.readOne(stream.recv(), FRAME, FRAME, FRAME))
                    IrohFrameCodec.write(stream.send(), "$secret ${proof.coreNodeId} ${proof.signature}", FRAME)
                    check(IrohFrameCodec.readOne(stream.recv(), FRAME, FRAME, FRAME) == "committed")
                    IrohFrameCodec.write(stream.send(), "received", FRAME)
                    stream.send().finish()
                    connection.closed()
                }
            }
        }
    } finally { withContext(NonCancellable) { endpoint.releaseManagedLoopback() } }
}
