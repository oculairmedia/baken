package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.joinwriter.turn.JoinedDial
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

    @Test
    fun unreachableDialKeepsJoinProtocol(): Unit = fixture { rig ->
        rig.unreachable = true
        rig.join(this)
        assertEquals(listOf(DEVICE_JOIN, DEVICE_JOIN), rig.protocols)
    }

    @Test
    fun lostRedemptionDoesNotAutomaticallyRejoin(): Unit = fixture { rig ->
        rig.lostRedemption = true
        rig.offer()
        rig.connect(this)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(DEVICE_JOIN, DEVICE_RESUME), rig.protocols)
        assertEquals("CONFLICT", rig.owner.outcome)
        assertEquals(0, rig.adds)
    }

    @Test
    fun expiredOfferAllowsExplicitRestart(): Unit = fixture { rig ->
        val pins = rig.owner.fingerprints
        rig.owner.startWith(this, rig.runtime, JoinedDial { _, _ -> "EXPIRED" })
        testScheduler.advanceUntilIdle()
        assertEquals("EXPIRED", rig.owner.outcome)
        rig.offer()
        rig.connect(this, newOffer = true)
        rig.runtime.active.await()
        assertEquals(pins, rig.owner.fingerprints)
        assertEquals(1, rig.adds)
    }

    @Test
    fun runtimeFailureIsRedactedAndRetryable(): Unit = fixture { rig ->
        rig.runtime.failStart = true
        rig.offer()
        rig.connect(this)
        testScheduler.advanceUntilIdle()
        assertEquals("Core failed to start (IllegalStateException)", rig.owner.outcome)
        rig.connect(this)
        rig.runtime.active.await()
        assertEquals(listOf(DEVICE_JOIN, DEVICE_RESUME), rig.protocols)
    }

    @Test
    fun failedCloseKeepsLockUntilRetry(): Unit = fixture { rig ->
        rig.runtime.failClose = true
        rig.owner.startWith(this, rig.runtime, JoinedDial { _, _ -> awaitCancellation() })
        assertFailsWith<IllegalStateException> { rig.owner.close() }
        assertFailsWith<IllegalStateException> { rig.open() }
        rig.owner.close()
        rig.open().close()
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
    var unreachable = false
    var lostRedemption = false
    var runtime = FakeRuntime()
        private set
    var owner = open()
        private set

    fun open(serverPins: DevicePins = pins): JoinedOwner {
        val address = PeerAddress(pins.core, listOf("127.0.0.1:1"), null).toShareText()
        return JoinedOwner.open(home, JoinedServer(serverPins, genesis.opId, "unused", address))
    }

    suspend fun join(scope: CoroutineScope) {
        offer()
        connect(scope)
        runtime.active.await()
    }

    fun offer() { host.offer(owner.fingerprints, true, deviceRights) }

    suspend fun connect(scope: CoroutineScope, newOffer: Boolean = false) {
        owner.startWith(scope, runtime, JoinedDial { protocol, exchange ->
            protocols += protocol
            when {
                unreachable -> "PENDING".also { unreachable = false }
                protocol == DEVICE_RESUME && lostRedemption -> "CONFLICT"
                else -> exchange(HostWire(host, owner.fingerprints.shell, pins.shell, protocol, fault(protocol)))
            }
        }, newOffer = newOffer)
    }

    private fun fault(protocol: String) = when {
        protocol != DEVICE_JOIN -> null
        lostRedemption -> "redemption"
        cut -> "committed"
        else -> null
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
    var failStart = false
    var failClose = false
    override suspend fun start(scope: CoroutineScope, device: JoiningDevice): Unit {
        if (failStart) {
            failStart = false
            error("private runtime detail")
        }
        events += "started"
    }
    override fun active(): Unit {
        assertEquals("started", events.last())
        active.complete(Unit)
    }
    override fun disconnected(): Unit { events += "disconnected" }
    override suspend fun close(): Unit {
        if (failClose) {
            failClose = false
            error("private close detail")
        }
        events.remove("started")
        events += "runtime closed"
    }
}

private class HostWire(
    private val host: GenerationHost,
    private val shell: String,
    override val peer: String,
    override val protocol: String,
    private val fault: String?,
) : DeviceJoinChannel {
    private val generation = if (protocol == DEVICE_JOIN) 1L else host.resumeGeneration(shell)
    private val closed = CompletableDeferred<Unit>()
    private val incoming = ArrayDeque<String>().apply {
        if (protocol == DEVICE_JOIN) add(host.secret(generation, shell))
    }

    override suspend fun readFrame(limit: Int): String? {
        if (fault == "committed" && incoming.firstOrNull() == "committed") throw DeviceJoinWireFailure()
        return incoming.removeFirstOrNull()
    }

    override suspend fun writeFrame(text: String, limit: Int): Unit {
        if (text != "received") {
            if (fault == "redemption") throw DeviceJoinWireFailure()
            sendBootstrap(text)
            return
        }
        host.received(generation, shell, deviceRights)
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
