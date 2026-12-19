package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.cli.commands.AppServerServeIrohProductionWiringTest.EmptyClient
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohEndpointBinding
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.node.serveIrohCarrierLink
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir

class WrapperCoreNetworkTest {
    @Test
    fun rejectsHostNamesLoopbackAndInvalidPorts(@TempDir root: File) {
        listOf("localhost:1234", "127.0.0.1:0", "0.0.0.0:-1", "0.0.0.0:65536").forEach { address ->
            assertThrows(IllegalArgumentException::class.java) {
                HeadlessCoreNetwork(root.resolve("unused"), address, directOnly = false)
            }
        }
    }

    @Test
    @Timeout(90)
    @EnabledIfSystemProperty(named = "bakenCoreLibrary", matches = ".+")
    fun realCorePublishesADifferentDirectAddressAlongsideTheKotlinEndpoint(@TempDir root: File) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val key = root.resolve("endpoint.key")
        val endpoint = IrohNodeEndpoint(
            appServerLinks = ::serveIrohCarrierLink,
            scope = scope,
            authPolicy = IrohAuthPolicy.PairedPeersOnly,
            binding = IrohEndpointBinding(relayConfig = IrohRelayConfig.Disabled, secretKeyPath = key.path),
            pairingService = IrohPairingService(InMemoryPairedPeerStore()),
        )
        val network = HeadlessCoreNetwork(key, "0.0.0.0:0", directOnly = true)
        val host = host(scope, root, network)
        val controller = DefaultAppServerController(EmptyClient)
        try {
            endpoint.create()
            host.start(controller)
            val text = checkNotNull(host.peerText())
            assertTrue(text.startsWith("baken-peer:v1:"))
            val address = parsePeerAddress(text)
            assertNotEquals(endpoint.nodeIdHex(), address.nodeId)
            assertTrue(address.direct.isNotEmpty())
            assertNull(address.relay)
            assertNull(this@WrapperCoreNetworkTest.host(scope, root, null).peerText())
        } finally {
            host.shutdown()
            controller.close()
            endpoint.shutdown()
            scope.cancel()
        }
    }

    @Test
    @Timeout(90)
    @EnabledIfSystemProperty(named = "bakenCoreLibrary", matches = ".+")
    fun optedInReplicaReportsItsRuntimeAndRejectsNonHolderInput(@TempDir root: File) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            withTimeout(60.seconds) { WrapperCoreReplica(root, scope).verify() }
        } finally {
            scope.cancel()
        }
    }

    private fun host(scope: CoroutineScope, root: File, network: HeadlessCoreNetwork?): AlwaysOnCore {
        val server = LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> error("unexpected child launch") },
            launch = { error("unexpected launch") },
            readyz = { false },
            scope = scope,
        )
        val backend = root.resolve("backend").apply { mkdirs() }
        return AlwaysOnCore(
            scope, WrapperCoreBindings(server, backend, "letta", null), root.resolve("store"),
            File(System.getProperty("bakenCoreLibrary")), PlatformSignals(flowOf(true), emptyFlow()), network,
        )
    }
}
