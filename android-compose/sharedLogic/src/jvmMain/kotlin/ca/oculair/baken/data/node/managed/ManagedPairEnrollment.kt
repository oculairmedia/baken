package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.core.CoreGenesisFile
import ca.oculair.baken.data.node.core.forCoreEndpoint

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.node.core.enrollment.DesktopAuthority
import ca.oculair.baken.data.node.core.enrollment.DesktopEnrollment
import ca.oculair.baken.data.node.core.enrollment.DesktopSlot
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.membership.EnrollmentResult
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.EndpointTicket
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The proof is input, not permission. The worker's coordinator verifies it on its own live carrier. */
internal suspend fun withManagedPairEnrollment(
    scope: CoroutineScope,
    pair: File,
    alpn: ByteArray,
    proofFor: suspend (EndpointTicket) -> NodeCoreBinding,
    onRetired: () -> Unit = {},
    run: suspend (DesktopEnrollment, String, String) -> Unit,
) {
    val hostShell = readManagedPairKey(pair.resolve("host/shell.key"))
    val hostKey = hostShell.forCoreEndpoint(true).loadOrCreate()
    val hostId = nodeIdOfSecretKey(hostKey)
    val genesis = CoreGenesisFile(pair).loadOrCreate { error("Missing pair genesis") }
    val authority = DesktopAuthority(genesis, hostId, { hostKey })
    val pairing = IrohPairingService(FilePairedPeerStore(pair.resolve("peers.json").toPath()))
    val endpoint = bindManagedLoopback(listOf(alpn), hostShell.loadOrCreate())
    try {
        val proof = proofFor(EndpointTicket.fromAddr(endpoint.addr()))
        checkNotNull(endpoint.acceptNext()).accept().connect().use { connection ->
            DesktopEnrollment(pairing, DesktopSlot(pair), authority, { true }, scope, onRetired) {}.use { enrollment ->
                check(enrollment.resume(connection, proof) == EnrollmentResult.ACTIVE)
                run(enrollment, hostId, proof.coreNodeId)
            }
        }
    } finally {
        withContext(NonCancellable) { endpoint.releaseManagedLoopback() }
    }
}

internal fun readManagedPairKey(file: File): FixedIrohSecretKeyStore {
    check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() == IrohSecretKeyStores.KEY_BYTES.toLong())
    return FixedIrohSecretKeyStore(file.readBytes())
}

internal suspend fun bindManagedLoopback(
    alpns: List<ByteArray> = emptyList(),
    secretKey: ByteArray? = null,
): Endpoint {
    val endpoint = Endpoint.bind(
        EndpointOptions(
            preset = presetMinimal(),
            bindAddr = "127.0.0.1:0",
            relayMode = RelayMode.disabled(),
            alpns = alpns,
            secretKey = secretKey,
        ),
    )
    var ready = false
    try {
        awaitDirectAddresses(endpoint)
        ready = true
    } finally {
        if (!ready) withContext(NonCancellable) { endpoint.releaseManagedLoopback() }
    }
    return endpoint
}

/** The direct addresses [endpoint] reports, waiting until it reports one. */
private suspend fun awaitDirectAddresses(endpoint: Endpoint): List<String> = withTimeout(10.seconds) {
    var direct = endpoint.addr().directAddresses()
    while (direct.isEmpty()) {
        delay(50.milliseconds)
        direct = endpoint.addr().directAddresses()
    }
    direct
}

/** Shuts this endpoint down and releases it, ignoring failures. */
internal suspend fun Endpoint.releaseManagedLoopback() {
    runCatching { shutdown() }
    runCatching { close() }
}
