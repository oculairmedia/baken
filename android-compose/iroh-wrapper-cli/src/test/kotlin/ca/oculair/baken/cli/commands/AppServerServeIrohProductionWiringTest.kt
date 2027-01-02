package ca.oculair.baken.cli.commands

import ca.oculair.baken.cli.commands.wiring.ProcessHooks
import ca.oculair.baken.cli.commands.wiring.runWithLifecycleCleanup
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRegistry
import ca.oculair.baken.data.controller.node.iroh.SubagentRegistrySource
import ca.oculair.baken.data.controller.node.iroh.SubagentTodosSnapshot
import ca.oculair.baken.data.controller.reconnect.ReconnectingClientState
import ca.oculair.baken.data.model.SubagentEntry
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours

class AppServerServeIrohProductionWiringTest {
    @Test
    fun ipv4BindAcceptsOnlyCanonicalLiterals() {
        assertTrue(isBindIpv4("0.0.0.0"))
        assertTrue(isBindIpv4("192.0.2.5"))
        listOf("host", "::1", "1.2.3.4:4501", "1.2.3.256", "1.2.3.04", "1.2.3").forEach {
            assertFalse(isBindIpv4(it), it)
        }
    }

    @Test
    fun `notebook listener requires a separate explicit peer allowlist`() {
        val peer = "a".repeat(64)
        assertEquals(null, parseNotebookPeers(null, null))
        assertEquals(setOf(peer), parseNotebookPeers("/tmp/notebook", " $peer,$peer "))
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            parseNotebookPeers("/tmp/notebook", null)
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            parseNotebookPeers(null, peer)
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            parseNotebookPeers("/tmp/notebook", "")
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            parseNotebookPeers("/tmp/notebook", "NOT_A_PEER")
        }
    }

    @Test
    fun `lifecycle cleanup cancels scope and runs cleanup upon cancellation`() = runTest {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        var cleanupRan = false

        val job = launch {
            runWithLifecycleCleanup(
                cleanup = {
                    cleanupRan = true
                    scope.cancel()
                },
                process = ProcessHooks(
                    register = {},
                    deregister = {},
                    exit = { error("unexpected exit") },
                ),
            ) {
                delay(1.hours)
            }
        }

        testScheduler.runCurrent()
        assertFalse(cleanupRan)
        assertTrue(scope.isActive)

        job.cancel()
        job.join()

        assertTrue(cleanupRan)
        assertFalse(scope.isActive)
    }

    @Test
    fun `lifecycle cleanup runs exactly once across exception and shutdown hook`() = runTest {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val cleanupCount = java.util.concurrent.atomic.AtomicInteger(0)
        var registeredHook: Thread? = null

        val failure = runCatching {
            runWithLifecycleCleanup(
                cleanup = {
                    cleanupCount.incrementAndGet()
                    scope.cancel()
                },
                process = ProcessHooks(
                    register = { registeredHook = it },
                    deregister = {},
                    exit = { throw IllegalStateException("process exited: $it") },
                ),
            ) {
                throw java.io.IOException("partial initialization failure")
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(1, cleanupCount.get())
        assertFalse(scope.isActive)

        // Simulate shutdown hook firing afterwards; cleanup must not run twice
        registeredHook?.run()
        assertEquals(1, cleanupCount.get())
    }
    @Test
    fun `runtime readiness waits for management lane readiness`() = runTest {
        val state = MutableStateFlow<ReconnectingClientState>(ReconnectingClientState.Connecting(attempt = 0))

        val waiting = async { awaitManagementLaneReady(state) }
        testScheduler.runCurrent()
        assertFalse(waiting.isCompleted)

        state.value = ReconnectingClientState.Ready(connectionEpoch = 1)
        waiting.await()
    }

    @Test
    fun `runtime readiness fails when management lane gives up`() = runTest {
        val state = MutableStateFlow<ReconnectingClientState>(ReconnectingClientState.GaveUp("auth rejected"))

        val failure = runCatching { awaitManagementLaneReady(state) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun `production router always registers controller-native subagent routes`() {
        val controller = DefaultAppServerController(EmptyClient)

        val defaultRouter = buildProductionAdminRouter(controller = controller)
        val explicit = buildProductionAdminRouter(controller = controller, subagentRegistrySource = EmptySource)

        val readMethods = AdminRpcRegistry.subagentMethods - "subagent.dismiss"
        assertTrue(defaultRouter.registeredMethods.containsAll(readMethods))
        assertTrue(explicit.registeredMethods.containsAll(readMethods))
        assertFalse("subagent.dismiss" in defaultRouter.registeredMethods)
        assertFalse("subagent.dismiss" in explicit.registeredMethods)
    }

    @Test
    fun `beads routes are registered only when configured`() {
        val controller = DefaultAppServerController(EmptyClient)
        val absent = buildProductionAdminRouter(controller = controller)
        val configured = buildProductionAdminRouter(controller = controller, beadsBaseUrl = "http://127.0.0.1:9")
        val expected = ca.oculair.baken.data.controller.node.iroh.beads.BeadsRoutes.let { it.reads.keys + it.writes.keys }
        assertTrue(absent.registeredMethods.none { it.startsWith("beads.") })
        assertEquals(expected, configured.registeredMethods.filter { it.startsWith("beads.") }.toSet())
    }

    private object EmptySource : SubagentRegistrySource {
        override suspend fun list(conversationId: String, includeTerminal: Boolean): List<SubagentEntry> = emptyList()
        override suspend fun todos(conversationId: String, toolCallId: String): SubagentTodosSnapshot? = null
    }

    internal object EmptyClient : AppServerClient {
        override val events: Flow<AppServerReceivedFrame> = emptyFlow()
        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unused")
        override suspend fun input(command: AppServerCommand.Input) = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = error("unused")
    }
}
