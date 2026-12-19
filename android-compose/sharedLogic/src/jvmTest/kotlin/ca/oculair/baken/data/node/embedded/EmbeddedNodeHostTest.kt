package ca.oculair.baken.data.node.embedded

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.node.JvmAppServerHttpClients
import ca.oculair.baken.data.node.NodeConfig
import ca.oculair.baken.data.node.NodeEndpointConfig
import ca.oculair.baken.data.node.NodeLog
import ca.oculair.baken.data.node.NodePorts
import ca.oculair.baken.data.node.attach.NodeSessionAppServerTransport
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeCredential
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.node.carrier.NodeOpenRequest
import ca.oculair.baken.data.node.carrier.NodeSession
import ca.oculair.baken.data.node.host.AppServerProcessSource
import ca.oculair.baken.data.runtime.host.LocalAppServerLease
import ca.oculair.baken.data.transport.appserver.AppServerConnectionState
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The embedded node's lifecycle, driven through the shell's own session: it starts on the first dial, a restart loses
 * the links to its generation and releases that generation's App Server lease, and a closed node refuses dials. The
 * App Server lease points nowhere: the node's controller only reconnects in the background, which these checks never
 * wait on.
 */
class EmbeddedNodeHostTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateDir: File = Files.createTempDirectory("embedded-node").toFile()
    private val leases = AtomicInteger()
    private val released = AtomicInteger()

    private val node = host()

    private fun host(
        beforeConfig: () -> Unit = {},
        acquire: suspend () -> LocalAppServerLease? = { lease() },
    ) = EmbeddedNodeHost(
        EmbeddedNodeSpec(
            config = {
                beforeConfig()
                NodeConfig(
                    modelExposureFile = File(stateDir, "model-exposure.json").path,
                    requestTimeoutMs = 1_000,
                    endpoint = NodeEndpointConfig(bindAddr = "127.0.0.1:0"),
                )
            },
            ports = NodePorts(httpClients = JvmAppServerHttpClients, log = SilentLog),
            tools = { ExternalToolRegistry.factoryDefault() },
            appServer = acquire,
        ),
        scope,
    )

    @AfterTest
    fun tearDown() {
        runBlocking {
            node.stopAndJoin()
            scope.coroutineContext.job.cancelAndJoin()
        }
        stateDir.deleteRecursively()
    }

    @Test
    fun theFirstDialStartsTheNodeAndTheShellIsAdmittedByItsCarrier() = scenario {
        assertFalse(node.running.value)
        val session = open()
        assertTrue(node.running.value)
        assertEquals(EmbeddedNodeHost.NODE_IDENTITY, session.node)
        assertEquals(1, leases.get(), "one generation, one App Server lease")
        assertEquals("admin_rpc_response", session.adminRpc("health.check", null).type, "the node's router answers the shell")
        open()
        assertEquals(1, leases.get(), "a second shell attaches to the running generation")
    }

    @Test
    fun aRestartLosesTheLinksAndReleasesTheLease() = scenario {
        val session = open()
        val transport = NodeSessionAppServerTransport(session, scope)
        node.restart()
        // restart() returns only once the old generation has wound down, and its lease goes with it.
        assertEquals(1, released.get(), "the old generation's lease is released before restart() returns")
        assertEquals(NodeLinkClosure.LOST, session.closure.first { it != null })
        assertIs<AppServerConnectionState.Failed>(transport.connectionState.first { it !is AppServerConnectionState.Ready })
        open()
        assertEquals(2, leases.get(), "the next dial starts a new generation")
    }

    /**
     * The node's router answers a one-shot method called through the streamed call with its one response, and the
     * stream ends there. Multi-frame streams and early cancellation are covered against a streaming node in
     * `NodeSessionAdminRpcStreamTest`.
     */
    @Test
    fun aOneShotMethodThroughTheStreamedCallEndsAfterItsResponse() = scenario {
        val frames = open().adminRpcStream("health.check", null).toList()
        assertEquals(listOf("admin_rpc_response"), frames.map { it.type })
    }

    @Test
    fun aClosedNodeRefusesDialsAndAnotherAddressIsUnreachable() = scenario {
        val elsewhere = runCatching { node.dial(NodeAddress("in-process:elsewhere")) }.exceptionOrNull()
        assertIs<NodeCarrierFailure.Unreachable>((elsewhere as NodeCarrierException).failure)
        node.close()
        val closed = runCatching { open() }.exceptionOrNull()
        assertIs<NodeCarrierFailure.Unreachable>((closed as NodeCarrierException).failure)
    }

    @Test
    fun repeatedQuitWaitsForLostLinksAndReleasesTheLeaseOnce() = scenario {
        val session = open()
        node.close()
        node.stopAndJoin()
        node.close()
        node.stopAndJoin()

        assertFalse(node.running.value)
        assertEquals(NodeLinkClosure.LOST, session.closure.value)
        assertEquals(1, released.get())
        assertFailsWith<NodeCarrierException> { open() }
    }

    @Test
    fun quitDuringAcquisitionIncludesTheLateLeaseEvenIfTheFirstWaiterIsCancelled() = scenario {
        val entered = CompletableDeferred<Unit>()
        val permit = CompletableDeferred<Unit>()
        val late = BundledRuntimeNode(
            ownedProcess = AppServerProcessSource.Owned { null },
            backendDirectory = { File(stateDir, "backend") },
            appServer = {
                entered.complete(Unit)
                // The underlying acquisition has already committed and must return its lease.
                withContext(NonCancellable) { permit.await() }
                lease()
            },
            logFile = File(stateDir, "runtime.log"),
            stateDirectory = stateDir,
        )
        val opening = async { assertFailsWith<NodeCarrierException> { late.carrier.dial(EmbeddedNodeHost.ADDRESS) } }
        entered.await()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { late.stopAndJoin() }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { late.stopAndJoin() }
        try {
            first.cancel()
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)
            assertFailsWith<NodeCarrierException> { late.carrier.dial(EmbeddedNodeHost.ADDRESS) }
        } finally {
            permit.complete(Unit)
        }
        first.join()
        second.join()
        assertEquals(1, leases.get())
        assertEquals(1, released.get())
        assertFalse(late.running.value)
        assertIs<NodeCarrierFailure.Unreachable>(opening.await().failure)
    }

    @Test
    fun cancelledRestartDoesNotLetANewDialOvertakeStartupCleanup() = scenario {
        val entered = CompletableDeferred<Unit>()
        val finishing = CompletableDeferred<Unit>()
        val permit = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val restarting = host {
            if (attempts.incrementAndGet() > 1) error("replacement started")
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    finishing.complete(Unit)
                    permit.await()
                }
            }
        }
        val first = async { assertFailsWith<NodeCarrierException> { restarting.dial(EmbeddedNodeHost.ADDRESS) } }
        entered.await()
        val reset = launch(start = CoroutineStart.UNDISPATCHED) { restarting.restart() }
        val next = try {
            finishing.await()
            reset.cancel()
            async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<IllegalStateException> { restarting.dial(EmbeddedNodeHost.ADDRESS) }
            }.also {
                assertFalse(reset.isCompleted)
                assertFalse(it.isCompleted)
                assertEquals(1, attempts.get())
            }
        } finally {
            permit.complete(Unit)
        }
        reset.join()
        assertIs<NodeCarrierFailure.Unreachable>(first.await().failure)
        assertEquals("replacement started", next.await().message)
        assertEquals(2, attempts.get())
        restarting.stopAndJoin()
    }

    @Test
    fun startupFailureReleasesItsLeaseBeforeReturningAndAllowsAnotherDial() = scenario {
        val failing = host(beforeConfig = { error("bad configuration") })
        repeat(2) { index ->
            val failure = assertFailsWith<IllegalStateException> { failing.dial(EmbeddedNodeHost.ADDRESS) }
            assertEquals("bad configuration", failure.message)
            assertEquals(index + 1, leases.get())
            assertEquals(leases.get(), released.get())
            assertFalse(failing.running.value)
        }
        failing.stopAndJoin()
        assertEquals(2, released.get())
    }

    private suspend fun open(): NodeSession =
        NodeSession.open(node, NodeOpenRequest(EmbeddedNodeHost.ADDRESS, NodeCredential.CarrierIdentity), scope)

    private fun lease(): LocalAppServerLease {
        leases.incrementAndGet()
        return object : LocalAppServerLease {
            override val serverUrl: String = "ws://127.0.0.1:9"
            override val bearerToken: String = "unused"

            override fun close() {
                released.incrementAndGet()
            }
        }
    }

    private fun scenario(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30.seconds) { body() } }

    private object SilentLog : NodeLog {
        override fun info(line: String) = Unit

        override fun error(line: String) = Unit
    }
}
