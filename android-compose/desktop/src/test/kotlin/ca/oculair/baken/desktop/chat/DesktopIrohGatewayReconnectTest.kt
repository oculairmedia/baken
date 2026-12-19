package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.controller.reconnect.AppServerAuthenticationException
import ca.oculair.baken.data.controller.reconnect.AppServerClientGeneration
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerConnectionState
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.iroh.DirectAppServerDial
import ca.oculair.baken.data.transport.iroh.IrohAuthFailure
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * letta-mobile-by4vm.56: the desktop's iroh:// gateway mints its QUIC connections through the shared
 * reconnect owner, as ws:// does. A lost connection is redialled behind the same gateway and client
 * (no [DesktopChatController.retryConnection] rebuild), and its status reaches the chat controller's
 * watcher; a refused auth is reported at once instead of retried.
 */
class DesktopIrohGatewayReconnectTest {

    @Test
    fun sessionSuppliesTheAuthenticatedClientCapabilitiesAndLossSignal() = runBlocking {
        val minter = DesktopIrohGenerationMinter(IROH_URL, "test-token", { error("no native bind") }, this)
        val session = FakeGeneration(AppServerConnectionState.Ready)
        val steps = CopyOnWriteArrayList<String>()
        val released = CompletableDeferred<Unit>()
        val generation = minter.mintSession(
            listOf<suspend () -> Unit>(
                { steps.add("shutdown") },
                {
                    steps.add("endpoint")
                    released.complete(Unit)
                },
            ),
        ) { ticket, config, owner ->
            assertEquals("node-under-test", ticket)
            assertEquals(IROH_URL, config.baseShimUrl)
            assertEquals("test-token", config.token)
            assertTrue(owner.coroutineContext.job in coroutineContext.job.children)
            session.dial { reason -> steps.add(reason) }
        }
        try {
            assertSame(session.client, generation.client)
            assertEquals(setOf("frame_part"), minter.hostCapabilities)
            assertSame(session.state, generation.connectionState)
            val failed = AppServerConnectionState.Failed(terminal = false, reason = "link lost")
            session.state.value = failed
            assertEquals(failed, generation.connectionState.value)
        } finally {
            generation.close("link lost")
            generation.close("already closed")
        }
        withTimeout(TIMEOUT) { released.await() }
        assertEquals(listOf("link lost", "shutdown", "endpoint"), steps.toList())
    }

    @Test
    fun refusedSessionReleasesItsEndpointAndReportsTerminalAuthentication() = runBlocking {
        val minter = DesktopIrohGenerationMinter(IROH_URL, null, { error("no native bind") }, this)
        val released = CompletableDeferred<Unit>()
        val denied = IrohAuthFailure("pairing_required")
        val failure = assertFailsWith<AppServerAuthenticationException> {
            minter.mintSession(listOf<suspend () -> Unit>({ released.complete(Unit) })) { _, config, _ ->
                assertEquals("", config.token)
                throw denied
            }
        }
        withTimeout(TIMEOUT) { released.await() }
        assertSame(denied, failure.cause)
        assertTrue(minter.hostCapabilities.isEmpty())
    }

    @Test
    fun cancelledHandshakeClosesAnAlreadyOpenedSessionBeforeReleasingTheEndpoint() = runBlocking {
        val minter = DesktopIrohGenerationMinter(IROH_URL, null, { error("no native bind") }, this)
        val steps = CopyOnWriteArrayList<String>()
        val released = CompletableDeferred<Unit>()
        val releaseEndpoint: suspend () -> Unit = {
            steps.add("endpoint")
            released.complete(Unit)
        }
        assertFailsWith<CancellationException> {
            minter.mintSession(listOf(releaseEndpoint)) { _, _, owner ->
                owner.cancel()
                FakeGeneration(AppServerConnectionState.Ready).dial { steps.add("session") }
            }
        }
        withTimeout(TIMEOUT) { released.await() }
        assertEquals(listOf("session", "endpoint"), steps.toList())
        assertTrue(minter.hostCapabilities.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aLostIrohConnectionIsRedialledBehindTheSameGateway() = runTest(StandardTestDispatcher()) {
        val generations = FakeIrohGenerations()
        val gateway = builder(backgroundScope, generations).create(remoteConfig(), DesktopAppServerRuntimeConfig(serverUrl = IROH_URL))
        try {
            runCurrent()
            assertTrue(gateway.ownsReconnect, "the iroh gateway owns its reconnect now")
            val initial = assertIs<ChannelTransportState.Connected>(gateway.connectionState.value)
            assertEquals(1L, initial.connectionEpoch)

            // Observe the status as it is published, even when the retry jitter picks zero.
            val wake = async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                gateway.connectionState.first { it is ChannelTransportState.Disconnected && it.willReconnect }
                assertEquals(1, generations.mintedCount.value, "the wake precedes the redial")
                assertTrue(gateway.resumeSession(), "a wake cuts the backoff short instead of rebuilding the gateway")
            }
            generations.minted.single().state.value = AppServerConnectionState.Failed(terminal = false, reason = "connection_closed")
            runCurrent()

            assertTrue(wake.isCompleted, "the gateway published a retryable disconnect")
            wake.await()
            assertEquals(2, generations.mintedCount.value, "the redial needs no clock advance")
            val recovered = assertIs<ChannelTransportState.Connected>(gateway.connectionState.value)
            assertEquals(initial.connectionEpoch + 1, recovered.connectionEpoch)
            assertTrue(generations.minted.first().closed, "the dead generation is closed")
        } finally {
            gateway.close()
        }
    }

    @Test
    fun aRefusedAuthOnTheFirstDialIsReportedAtOnce() = runBlocking {
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val generations = FakeIrohGenerations(
            firstState = AppServerConnectionState.Failed(terminal = true, reason = "Desktop iroh App Server auth failed: revoked"),
        )
        try {
            val failure = assertFailsWith<IllegalStateException> {
                builder(controllerScope, generations).create(remoteConfig(), DesktopAppServerRuntimeConfig(serverUrl = IROH_URL))
            }
            assertEquals("Desktop iroh App Server auth failed: revoked", failure.message)
            assertEquals(1, generations.mintedCount.value, "a refusal is terminal, never redialled")
        } finally {
            controllerScope.cancel()
        }
    }

    private fun builder(scope: CoroutineScope, generations: DesktopIrohGenerationSource) = DesktopAppServerChatGatewayBuilder(
        controllerScope = scope,
        irohIdentity = { ByteArray(32) },
        irohGenerations = { _, _, _ -> generations },
    )

    private fun remoteConfig() = LettaConfig(
        id = "desktop-iroh-reconnect-test",
        mode = LettaConfig.Mode.SELF_HOSTED,
        serverUrl = IROH_URL,
    )

    private class FakeGeneration(initial: AppServerConnectionState) {
        val state = MutableStateFlow(initial)
        val client = IdleClient()

        @Volatile
        var closed = false

        fun dial(onClose: suspend (String) -> Unit) = DirectAppServerDial(
            client = client,
            connectionState = state,
            streamFrames = client.events,
            hostCapabilities = setOf("frame_part"),
            adminRpc = { _, _, _ -> error("adminRpc unused") },
            close = onClose,
        )
    }

    private class FakeIrohGenerations(
        private val firstState: AppServerConnectionState = AppServerConnectionState.Ready,
    ) : DesktopIrohGenerationSource {
        override val hostCapabilities: Set<String> = emptySet()
        val minted = CopyOnWriteArrayList<FakeGeneration>()
        val mintedCount = MutableStateFlow(0)

        override suspend fun mint(): AppServerClientGeneration {
            val generation = FakeGeneration(if (minted.isEmpty()) firstState else AppServerConnectionState.Ready)
            minted += generation
            mintedCount.value = minted.size
            return AppServerClientGeneration(generation.client, generation.state) { generation.closed = true }
        }
    }

    /** A generation's client: nothing is watched in these tests, so recovery issues no calls. */
    private class IdleClient : AppServerClient {
        override val events: Flow<AppServerReceivedFrame> = MutableSharedFlow()

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart): AppServerInboundFrame.RuntimeStartResponse =
            error("runtime_start unused")
        override suspend fun input(command: AppServerCommand.Input) = Unit
        override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse = error("sync unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse =
            error("abort unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse =
            error("adminRpc unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = Unit
    }

    private companion object {
        const val IROH_URL = "iroh://node-under-test"
        val TIMEOUT = 5.seconds
    }
}
