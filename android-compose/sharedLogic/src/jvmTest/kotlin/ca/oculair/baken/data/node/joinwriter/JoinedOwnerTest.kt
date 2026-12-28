package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.core.toShareText
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.info.NodeCoreBinding
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JoinedOwnerTest {
    @Test
    fun firstJoinActivatesAfterCommit(): Unit = fixture { rig ->
        rig.join(this)
        assertEquals(listOf(DEVICE_JOIN), rig.protocols)
        assertEquals(1, rig.adds)
    }

    @Test
    fun lostLastAnswerDoesNotAddTwice(): Unit = fixture { rig ->
        rig.cut = true
        rig.join(this)
        assertEquals(listOf(DEVICE_JOIN, DEVICE_RESUME), rig.protocols)
        assertEquals(1, rig.adds)
    }

    @Test
    fun restartResumesSameIdentity(): Unit = fixture { rig ->
        rig.join(this)
        val pins = rig.owner.fingerprints
        rig.restart()
        rig.connect(this)
        rig.runtime.active.await()
        assertEquals(pins, rig.owner.fingerprints)
        assertEquals(listOf(DEVICE_JOIN, DEVICE_RESUME), rig.protocols)
        assertEquals(1, rig.adds)
    }

    @Test
    fun terminalRefusalStopsRetries(): Unit = fixture { rig ->
        var attempts = 0
        rig.owner.startWith(this, rig.runtime, JoinedDial { _, _ -> attempts++; "RETIRED" })
        testScheduler.advanceUntilIdle()
        assertEquals("RETIRED", rig.owner.outcome)
        assertEquals(1, attempts)
    }

    @Test
    fun refusesSecondOwnerAndChangedPins(): Unit = fixture { rig ->
        val error = assertFailsWith<IllegalStateException> { rig.open() }
        assertTrue(error.message.orEmpty().contains("locked"))
        rig.owner.close()
        assertFailsWith<IllegalStateException> { rig.open(DevicePins("bc".repeat(32), rig.pins.core)) }
    }

    @Test
    fun closeDuringDialClosesInOrder(): Unit = fixture { rig ->
        val dialed = CompletableDeferred<Unit>()
        rig.owner.startWith(this, rig.runtime, JoinedDial { _, _ ->
            dialed.complete(Unit)
            try { awaitCancellation() } finally { rig.runtime.events += "dial closed" }
        })
        dialed.await()
        rig.owner.close()
        rig.owner.close()
        assertEquals(listOf("dial closed", "runtime closed"), rig.runtime.events)
        rig.restart()
    }

    private fun fixture(block: suspend TestScope.(Rig) -> Unit): Unit = runTest {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null)
        val dir = Files.createTempDirectory("joined-owner").toFile()
        try {
            val rig = Rig(dir)
            try { block(rig) } finally { rig.owner.close() }
        } finally {
            dir.deleteRecursively()
        }
    }
}

private class Rig(dir: java.io.File) {
    private val home = Files.createDirectory(dir.resolve("pc").toPath())
    private val key = ByteArray(32) { 7 }
    val pins = DevicePins("ab".repeat(32), nodeIdOfSecretKey(key))
    private val genesis = signGenesisOp(key, GenesisRequest("host", null, ByteArray(16), 0uL))
    private var head = genesis.opId
    var adds = 0
        private set
    private val host = GenerationHost(dir, pins, genesis, { key.copyOf() }, { 0L }, { head }) { _, op ->
        adds++
        head = op.opId
    }
    val protocols = mutableListOf<String>()
    var cut = false
    var runtime = FakeRuntime()
        private set
    var owner = open()
        private set

    fun open(serverPins: DevicePins = pins): JoinedOwner {
        val address = PeerAddress(pins.core, listOf("127.0.0.1:1"), null).toShareText()
        return JoinedOwner.open(home, JoinedServer(serverPins, genesis.opId, "unused", address))
    }

    suspend fun join(scope: CoroutineScope) {
        host.offer(owner.fingerprints, true, deviceRights)
        connect(scope)
        runtime.active.await()
    }

    suspend fun connect(scope: CoroutineScope) {
        owner.startWith(scope, runtime, JoinedDial { protocol, exchange ->
            protocols += protocol
            exchange(HostWire(host, owner.fingerprints.shell, pins.shell, protocol, cut && protocol == DEVICE_JOIN))
        })
    }

    suspend fun restart() {
        owner.close()
        owner = JoinedOwner.open(home)
        runtime = FakeRuntime()
    }
}

private class FakeRuntime : JoinedOwnerRuntime {
    val active = CompletableDeferred<Unit>()
    val events = mutableListOf<String>()
    override suspend fun start(scope: CoroutineScope, device: JoiningDevice): Unit { events += "started" }
    override fun active(): Unit {
        assertEquals(listOf("started"), events)
        active.complete(Unit)
    }
    override fun disconnected(): Unit { events += "disconnected" }
    override suspend fun close(): Unit { events += "runtime closed" }
}

private class HostWire(
    private val host: GenerationHost,
    private val shell: String,
    override val peer: String,
    override val protocol: String,
    private val cut: Boolean,
) : DeviceJoinChannel {
    private val generation = if (protocol == DEVICE_JOIN) 1L else host.resumeGeneration(shell)
    private val closed = CompletableDeferred<Unit>()
    private val incoming = ArrayDeque<String>().apply {
        if (protocol == DEVICE_JOIN) add(host.secret(generation, shell))
    }

    override suspend fun readFrame(limit: Int): String? = incoming.removeFirstOrNull()

    override suspend fun writeFrame(text: String, limit: Int): Unit {
        if (text != "received") {
            sendBootstrap(text)
            return
        }
        host.received(generation, shell, deviceRights)
        if (cut) throw DeviceJoinWireFailure()
    }

    private fun sendBootstrap(text: String) {
        val proof = if (protocol == DEVICE_RESUME) {
            Json.decodeFromString(NodeCoreBinding.serializer(), text)
        } else {
            val (secret, core, signature) = text.split(' ')
            host.redeem(generation, shell, secret)
            NodeCoreBinding(core, signature)
        }
        host.pin(generation, shell, proof, deviceRights)
        host.ensureAdd(generation)
        incoming += "committed"
        incoming += host.commit(generation)
    }

    override suspend fun finish(): Unit = Unit
    override suspend fun awaitClosed(): Unit = closed.await()
    override fun close(): Unit { closed.complete(Unit) }
}
