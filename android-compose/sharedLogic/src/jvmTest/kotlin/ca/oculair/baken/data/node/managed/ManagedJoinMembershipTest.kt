package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.deviceCarrier
import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.node.core.enrollment.DesktopEnvelope
import ca.oculair.baken.data.node.core.enrollment.DesktopReceipt
import ca.oculair.baken.data.node.core.enrollment.DesktopSlot
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.JoinDenied
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.core.device.snapshot
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal class ManagedJoinMembershipTest {
    @BeforeTest
    fun requireNativeLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run managed host contracts")
    }

    @Test
    fun differingAndMultipleHeadsRefuse(): Unit = trial {
        val host = open()
        val pins = desktop().pins
        for (heads in listOf(listOf("other"), listOf(genesis.opId, "other"))) {
            core.current = heads
            assertEquals("CONFLICT", assertFailsWith<JoinDenied> { host.offer(pins, true, deviceRights) }.outcome)
            assertTrue(core.published.isEmpty())
        }
    }

    @Test
    fun journalReplayUsesIdenticalOperation(): Unit = trial {
        val desktop = desktop()
        val host = open()
        val shell = desktop.pins.shell
        val generation = host.offer(desktop.pins, true, deviceRights)
        host.redeem(generation, shell, host.secret(generation, shell))
        host.pin(generation, shell, desktop.binding(owner.shell), deviceRights)
        host.ensureAdd(generation)
        val saved = host.snapshot()
        assertTrue(core.published.isEmpty())
        now++
        val reopened = open()
        reopened.ensureAdd(generation)
        assertEquals(saved.chain, reopened.commit(generation))
        assertEquals(saved.head, core.published.single().opId)
        core.members += desktop.pins.core
        assertEquals(ManagedSlotInventory.Known, inventory())
        assertEquals("SLOT_OCCUPIED", assertFailsWith<JoinDenied> {
            reopened.offer(desktop("third").pins, true, deviceRights)
        }.outcome)
    }

    @Test
    fun unclearMemberIsRefused(): Unit = trial {
        assertEquals(ManagedSlotInventory.Empty, inventory())
        core.members += desktop().pins.core
        val refused = assertIs<ManagedSlotInventory.Refused>(inventory())
        assertTrue(refused.reason.contains("legacy receipt"))
    }

    @Test
    fun verifiedLegacyImportKeepsSlotOccupied(): Unit = trial {
        val peer = desktop().pins
        installLegacy(peer)
        val legacy = assertIs<ManagedSlotInventory.Legacy>(inventory())
        val host = open()
        host.importLegacy(legacy.peer, legacy.add)
        assertEquals(ManagedSlotInventory.Known, inventory())
        assertEquals("SLOT_OCCUPIED", assertFailsWith<JoinDenied> {
            host.offer(desktop("third").pins, true, deviceRights)
        }.outcome)
    }

    @Test
    fun callbackThreadDoesNotRunBlockingCoreReads(): Unit = trial {
        val thread = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "core-callback").apply { isDaemon = true } }
        try {
            thread.submit {
                core.callback = Thread.currentThread()
                open().offer(desktop().pins, true, deviceRights)
            }.get(5, TimeUnit.SECONDS)
        } finally {
            thread.shutdownNow()
        }
    }

    @Test
    fun rejectsUnknownShellAndShutdownEndsSession(): Unit = trial {
        val host = open()
        val pins = desktop().pins
        host.offer(pins, true, deviceRights)
        runBlocking {
            val service = ManagedJoinService(this, deviceCarrier)
            try {
                service.start(host)
                assertEquals("CONFLICT", service.exchange(DEVICE_JOIN, owner.shell) { error("Unknown shell admitted") })
                val entered = CompletableDeferred<Unit>()
                val ended = CompletableDeferred<Unit>()
                val session = async {
                    service.exchange(DEVICE_JOIN, pins.shell) {
                        entered.complete(Unit)
                        try { awaitCancellation() } finally { ended.complete(Unit) }
                    }
                }
                withTimeout(5_000) {
                    entered.await()
                    service.shutdown()
                    ended.await()
                    session.join()
                }
                assertTrue(core.published.isEmpty())
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun privateControlRequiresMatchingConfirmationAndKeepsRunningOnRefusals(): Unit = trial {
        val host = open()
        var peerCore: String? = null
        val node = object : ca.oculair.baken.data.node.core.CoreNodeHandle by
            ca.oculair.baken.data.node.scratch.unusedCore() {
            override suspend fun membershipHeads() = core.heads()
            override suspend fun localPlacements() = emptyList<ca.oculair.baken.core.ffi.LocalPlacement>()
            override fun presenceViews() = kotlinx.coroutines.flow.flowOf(emptyList<ca.oculair.baken.core.ffi.PeerPresence>())
            override suspend fun membership() = ca.oculair.baken.core.ffi.MembershipView(genesis.opId, null, false,
                core.heads(), listOfNotNull(owner.core, peerCore.takeIf { includePeer }).map {
                    ca.oculair.baken.core.ffi.Member(it, ca.oculair.baken.core.ffi.MemberStatus.ACTIVE, null, null, emptyList())
                })
            var includePeer = false
            var waitForPeer = false
            override suspend fun moveAgent(agent: ca.oculair.baken.data.model.AgentId,
                target: ca.oculair.baken.data.node.core.CoreNodeId): ULong {
                if (waitForPeer) kotlinx.coroutines.awaitCancellation()
                throw ca.oculair.baken.core.ffi.CoreException.Refused("target_not_ready")
            }
        }
        runBlocking {
            val control = ManagedDeviceControl(host, node, { listOf("ticket=public-ticket") })
            val before = host.snapshot()
            assertEquals("ticket=public-ticket\n# Supply your own profilesFile and gatewayFile\nok", control.answer("identity"))
            assertEquals(before, host.snapshot())
            val desktop = desktop()
            val peer = desktop.pins
            peerCore = peer.core
            val fingerprints = "${peer.shell} ${peer.core}"
            assertTrue(control.answer("offer $fingerprints").endsWith("\nok"))
            val initial = host.snapshot()
            assertEquals("EMPTY", initial.phase.name)
            assertTrue(control.answer("confirm ${owner.shell} ${peer.core}").startsWith("refused: "))
            assertEquals("refused: removal is not available yet", control.answer("remove 1 confirm"))
            assertEquals("refused: unknown command", control.answer("invalid"))
            assertEquals(initial, host.snapshot())
            val answer = control.answer("confirm $fingerprints")
            assertEquals("Device may join now\nok", answer)
            val secret = host.secret(host.snapshot().generation, peer.shell)
            assertTrue(secret !in answer && secret !in control.answer("status"))
            val generation = host.snapshot().generation
            host.redeem(generation, peer.shell, secret)
            host.pin(generation, peer.shell, desktop.binding(owner.shell), deviceRights)
            host.ensureAdd(generation)
            host.commit(generation)
            assertEquals("COMMITTED", host.snapshot().phase.name)
            node.includePeer = true
            val move = "move agent-123 ${peer.core.take(8)}"
            assertEquals("refused: target_not_ready", control.answer(move))
            node.waitForPeer = true
            kotlinx.coroutines.test.runTest {
                assertEquals("unknown: move may still complete", control.answer(move))
                assertTrue(control.answer("status").endsWith("\nok"))
            }
        }
    }

    @Test
    fun preOfferConnectionCloseIsRetryableOnBothEnds(): Unit = trial {
        val desktop = desktop()
        val host = open()
        runBlocking {
            val service = ManagedJoinService(this, deviceCarrier)
            try {
                service.start(host)
                assertTrue(!service.handlers.first().authorize(
                    ca.oculair.baken.data.transport.identity.TransportPeerId(desktop.pins.shell),
                ))
                val server = ClosedJoinChannel(desktop.pins.shell)
                val client = ClosedJoinChannel(owner.shell)
                assertEquals("EXPIRED", ca.oculair.baken.data.node.devicejoin.serveDeviceJoin(
                    server, desktop.pins.shell, null, deviceRights, host,
                ))
                assertEquals("PENDING", ca.oculair.baken.data.node.devicejoin.connectDeviceJoin(
                    client, owner.shell, desktop, {}, {},
                ))
            } finally {
                service.shutdown()
            }
        }
    }

    private class ClosedJoinChannel(override val peer: String) : ca.oculair.baken.data.node.carrier.DeviceJoinChannel {
        override val protocol = DEVICE_JOIN
        override suspend fun readFrame(limit: Int): String? = null
        override suspend fun writeFrame(text: String, limit: Int) = error("Closed channel")
        override suspend fun finish() = Unit
        override suspend fun awaitClosed(): Unit = awaitCancellation()
        override fun close() = Unit
    }

    @Test
    fun adoptCreatesOnceAndPassesThroughCoreRefusal(): Unit = trial {
        var creates = 0
        val node = object : ca.oculair.baken.data.node.core.CoreNodeHandle by
            ca.oculair.baken.data.node.scratch.unusedCore() {
            override suspend fun createAgent(agent: ca.oculair.baken.data.model.AgentId) {
                if (agent.value == "direct") throw ca.oculair.baken.core.ffi.CoreException.Refused("direct_model")
                assertEquals("agent-copied", agent.value)
                creates++
            }

            override suspend fun placement(agent: ca.oculair.baken.data.model.AgentId) =
                if (creates == 0 || agent.value != "agent-copied") null else ca.oculair.baken.core.ffi.PlacementStatus(
                    agent.value, owner.core, 7uL, owner.core, "active", null, "active", 1uL,
                )
        }
        runBlocking {
            val control = ManagedDeviceControl(open(), node, { emptyList() })
            assertEquals("refused: expected a plain agent id", control.answer("adopt ../agent-copied"))
            assertEquals("refused: direct_model", control.answer("adopt direct"))
            repeat(2) { assertEquals("epoch=7\nok", control.answer("adopt agent-copied")) }
            assertEquals(1, creates)
        }
    }

    private fun trial(test: Trial.() -> Unit) {
        val root = Files.createTempDirectory("managed-join").toFile()
        try { Trial(root).test() } finally { root.deleteRecursively() }
    }

    private class Trial(val root: File) {
        private val key = ByteArray(32) { 7 }
        val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        val owner = DevicePins("ab".repeat(32), nodeIdOfSecretKey(key))
        var now = 0L
        val core = FakeCore(genesis, owner.core)
        fun open() = ManagedJoinMembership(core, owner, genesis.opId, { key.copyOf() }, { now }).openGenerationHost(root)
        fun desktop(dir: String = "desktop") = JoiningDevice.create(root.resolve(dir).apply { mkdir() }, owner, genesis.opId)
        fun installLegacy(peer: DevicePins) {
            val request = AddMemberRequest(genesis.opId, listOf(genesis.opId), peer.core, MemberPreset.DesktopNode, null, 0uL)
            val add = signAddMemberOp(key, request)
            val grant = PairedPeer(peer.shell, "desktop", 1L, setOf(IrohPeerCapabilities.ADMIN_FULL))
            FilePairedPeerStore(root.resolve("peers.json").toPath()).save(grant)
            DesktopSlot(root).create {
                DesktopReceipt("invite", genesis.opId, "DESKTOP", peer.shell, 1L, peer.core, DesktopEnvelope(add), true)
            }
            runBlocking { core.publishIfHead(genesis.opId, add) }
            core.members += peer.core
        }

        fun inventory() = runBlocking { inspectManagedSlot(core, open(), root) }
    }

    private class FakeCore(val genesis: SignedMembershipOp, owner: String) : ManagedJoinCore {
        var current = listOf(genesis.opId)
        var members = setOf(owner)
        var callback: Thread? = null
        val published = mutableListOf<SignedMembershipOp>()
        override suspend fun heads(): List<String> {
            check(Thread.currentThread() != callback)
            return current
        }
        override suspend fun ops() = listOf(genesis) + published
        override suspend fun activeMembers() = members
        override suspend fun publishIfHead(expected: String, op: SignedMembershipOp) {
            if (current.singleOrNull() != expected) return
            published += op
            current = listOf(op.opId)
        }
    }
}
