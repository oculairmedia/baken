package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.iroh.HOLDER_TURNS
import ca.oculair.baken.data.node.carrier.iroh.dialIrohHolderLink
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.joinwriter.turn.serveJoinedHolder
import ca.oculair.baken.data.node.scratch.unusedCore
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.release
import computer.iroh.EndpointAddr
import java.nio.file.Files
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class HolderLinkLoopbackTest {
    @BeforeTest fun requireNativeLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
    }

    @Test fun onlyCommittedDeviceCanAnswerOverIroh(): Unit = runBlocking {
        val root = Files.createTempDirectory("holder-link").toFile()
        val key = ByteArray(32) { 7 }
        val shell = ByteArray(32) { 9 }
        val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        val owner = DevicePins(nodeIdOfSecretKey(shell), nodeIdOfSecretKey(key))
        var head = genesis.opId
        val host = GenerationHost(root, owner, genesis, { key }, { 0L }, { head }) { _, op -> head = op.opId }
        val service = ManagedJoinService(this).also { it.start(host) }
        try {
            val device = JoiningDevice.create(root.resolve("desktop").apply { mkdir() }, owner, genesis.opId)
            val peer = TransportPeerId(device.pins.shell)
            val handler = service.handlers.single { it.alpn.decodeToString() == HOLDER_TURNS }
            val generation = host.offer(device.pins, true, deviceRights)
            assertFalse(handler.authorize(peer))
            host.redeem(generation, peer.value, host.secret(generation, peer.value))
            host.pin(generation, peer.value, device.binding(owner.shell), deviceRights)
            host.ensureAdd(generation)
            host.commit(generation)
            assertFalse(handler.authorize(TransportPeerId(owner.shell)))
            assertTrue(handler.authorize(peer))
            val listener = bindLoopbackEndpoint(listOf(handler.alpn), shell)
            try {
                val desktop = bindLoopbackEndpoint(secretKey = device.shellKey())
                try {
                    withTimeout(15_000) {
                        val server = async {
                            val incoming = checkNotNull(listener.acceptNext()).accept()
                            handler.accept(incoming.connect(), peer)
                        }
                        val client = async {
                            val local = listener.boundSockets().filter { it.startsWith("127.0.0.1:") }
                            EndpointAddr(listener.id(), null, local).use { address ->
                                dialIrohHolderLink(desktop, address) { link ->
                                    serveJoinedHolder(link) { request, emit ->
                                        emit(HolderTurnFrame.Accepted(request.id))
                                        emit(HolderTurnFrame.Answer(request.id, "hello "))
                                        emit(HolderTurnFrame.Answer(request.id, "world"))
                                        emit(HolderTurnFrame.Completed(request.id))
                                    }
                                }
                            }
                        }
                        val request = HolderTurnFrame.Request(RequestId("request"), AgentId("agent"),
                            ConversationId("default-agent"), 1uL, CoreNodeId(device.pins.core), "hello")
                        var result = service.holderTurns.ask(peer.value, request)
                        while (result == HolderTurnResult.Refused("holder not connected")) {
                            delay(10)
                            result = service.holderTurns.ask(peer.value, request)
                        }
                        assertEquals(HolderTurnResult.Answer("hello world"), result)
                        client.cancelAndJoin()
                        server.cancelAndJoin()
                    }
                } finally { withContext(NonCancellable) { desktop.release() } }
            } finally { withContext(NonCancellable) { listener.release() } }
        } finally {
            service.shutdown()
            root.deleteRecursively()
        }
    }

    @Test fun askRefusesLocalAgent(): Unit = runBlocking {
        val root = Files.createTempDirectory("holder-control").toFile()
        val key = ByteArray(32) { 7 }
        val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        val owner = DevicePins("aa".repeat(32), nodeIdOfSecretKey(key))
        val host = GenerationHost(root, owner, genesis, { key }, { 0L }, { genesis.opId }) { _, _ -> }
        val core = object : CoreNodeHandle by unusedCore() {
            override suspend fun placement(agent: AgentId) = PlacementStatus(
                agent.value, owner.core, 1uL, owner.core, "active", null, "active", 1uL,
            )
        }
        try {
            assertEquals("refused: agent is here", ManagedDeviceControl(host, core, { emptyList() }).answer("ask agent hello"))
        } finally { root.deleteRecursively() }
    }
}
