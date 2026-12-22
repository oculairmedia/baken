package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.node.managed.bindManagedLoopback
import ca.oculair.baken.data.node.core.enrollment.preStartBinding
import ca.oculair.baken.data.node.core.forCoreEndpoint
import ca.oculair.baken.data.node.managed.readManagedPairKey
import ca.oculair.baken.data.node.managed.releaseManagedLoopback
import ca.oculair.baken.data.node.managed.withManagedPairEnrollment
import computer.iroh.Connection
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Reopen the package-produced slot on a new carrier; the admin service must notify the same live generation. */
internal fun verifyFreshSessionRetirement(parent: Path) = runBlocking {
    val lib = File(System.getProperty("scratch.root"), "core/target/debug/libbaken_core.so")
    System.setProperty("uniffi.component.baken_core.libraryOverride", lib.path)
    val pair = parent.resolve("managed-pair").toFile()
    val desktop = readManagedPairKey(parent.resolve("managed-desktop/shell.key").toFile())
    val seed = desktop.loadOrCreate()
    val proof = preStartBinding(seed, desktop.forCoreEndpoint(true).loadOrCreate())
    val retired = AtomicInteger()
    val peer = bindManagedLoopback(secretKey = seed)
    val protocol = "baken/managed-trial/1".encodeToByteArray()
    var dial: kotlinx.coroutines.Deferred<Connection>? = null
    try {
        withTimeout(30_000) {
            withManagedPairEnrollment(this, pair, protocol, { ticket ->
                dial = async { peer.connect(ticket.endpointAddr(), protocol) }; proof
            }, onRetired = { retired.incrementAndGet() }) { enrollment, _, core ->
                check(enrollment.permits(core))
                peer.shutdown()
                checkNotNull(dial).await().close()
                while (enrollment.permits(core)) delay(10)
                check(retired.get() == 0)
                check(enrollment.pairing.revoke(nodeIdOfSecretKey(seed)))
                check(retired.get() == 1 && !enrollment.permits(core))
            }
        }
    } finally { peer.releaseManagedLoopback() }
}
