package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.devicejoin.DEVICE_DISCONNECTED
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.devicejoin.connectDeviceJoin
import ca.oculair.baken.data.node.devicejoin.serveDeviceJoin
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

internal class DeviceJoinIrohLoopbackTest {
    @BeforeTest
    fun requireLibrary(): Unit {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
    }

    @Test
    fun joinsAndResumesWithReopenedJournals(): Unit = runBlocking {
        val root = Files.createTempDirectory("device-join-loopback").toFile()
        val key = ByteArray(32) { 7 }
        val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        val owner = DevicePins(nodeIdOfSecretKey(ByteArray(32) { 9 }), nodeIdOfSecretKey(key))
        var head = genesis.opId
        var publications = 0
        fun openHost() = GenerationHost(root, owner, genesis, { key }, { 0L }, { head }) { before, operation ->
            assertEquals(head, before)
            head = operation.opId
            publications++
        }
        try {
            val home = root.resolve("desktop").apply { mkdir() }
            val device = JoiningDevice.create(home, owner, genesis.opId)
            val host = openHost()
            val generation = host.offer(device.pins, true, deviceRights)
            JoinLoopback.bind(ByteArray(32) { 9 }, listOf(DEVICE_JOIN, DEVICE_RESUME)) { listener ->
                val seed = home.resolve("keys").readText().take(64).hexToByteArray()
                JoinLoopback.bind(seed) { desktop ->
                    withTimeout(15.seconds) {
                        exchange(listener, desktop, owner.shell, device, host, generation)
                        val reopened = JoiningDevice.reopen(home, owner, genesis.opId, device.pins)
                        exchange(listener, desktop, owner.shell, reopened, openHost(), null)
                    }
                }
                assertEquals(1, publications)
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    private suspend fun exchange(
        listener: JoinLoopback,
        desktop: JoinLoopback,
        owner: String,
        member: JoiningDevice,
        host: GenerationHost,
        generation: Long?,
    ) = coroutineScope {
        val active = CompletableDeferred<Unit>()
        val resume = generation == null
        val protocol = if (resume) DEVICE_RESUME else DEVICE_JOIN
        val server = async {
            listener.accept { wire -> serveDeviceJoin(wire, member.pins.shell, generation, deviceRights, host) }
        }
        val client = async {
            desktop.dial(listener.ticket(), protocol) { wire ->
                connectDeviceJoin(wire, owner, member, { active.complete(Unit) }, {})
            }
        }
        active.await()
        client.cancelAndJoin()
        assertEquals(DEVICE_DISCONNECTED, server.await())
    }
}
