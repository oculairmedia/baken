package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.controller.reconnect.AppServerAuthenticationException
import ca.oculair.baken.data.controller.reconnect.AppServerClientGeneration
import ca.oculair.baken.data.node.openRemoteNodeSession
import ca.oculair.baken.data.transport.iroh.DirectAppServerDial
import ca.oculair.baken.data.transport.iroh.IrohAuthFailure
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectConfig
import ca.oculair.baken.data.transport.teardown.TransportTeardown
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Each iroh:// generation is a new node session. The desktop gateway hands
 * [mint] to the shared reconnect owner, so a lost QUIC connection is redialled behind one stable
 * client instead of rebuilding the gateway.
 */
interface DesktopIrohGenerationSource {
    /** What the host advertised in the latest successful auth, empty before. */
    val hostCapabilities: Set<String>

    /** Dials and authenticates one generation; throws when the dial fails before it is usable. */
    suspend fun mint(): AppServerClientGeneration
}

/**
 * Mints iroh:// generations: binds a local endpoint with the desktop's stable identity, dials the
 * backend over QUIC, waits for the connection and runs the auth/capability handshake. The
 * generation is Ready once authenticated and Failed when the QUIC connection is lost. A refused
 * auth is a terminal failure, so a revoked device is reported once instead of redialled. A failure
 * before the hand-off tears the endpoint and transport down before rethrowing.
 */
internal class DesktopIrohGenerationMinter(
    serverUrl: String,
    accessToken: String?,
    private val identity: () -> ByteArray,
    /** The session's client scope: each generation's transport runs in a child job of it. */
    private val scope: CoroutineScope,
) : DesktopIrohGenerationSource {
    private val config = IrohConnectConfig(serverUrl, accessToken.orEmpty(), "letta-desktop", "letta-desktop-iroh")

    @Volatile
    override var hostCapabilities: Set<String> = emptySet()
        private set

    override suspend fun mint(): AppServerClientGeneration {
        val endpoint = Endpoint.bind(EndpointOptions(relayMode = RelayMode.defaultMode(), secretKey = identity()))
        return mintSession(listOf({ endpoint.shutdown() }, { endpoint.close() })) { ticket, request, owner ->
            openRemoteNodeSession(endpoint, ticket, request, owner)
        }
    }

    /** The session owns its link. The desktop owns the endpoint and releases it after the link. */
    @Suppress("NoDetachedCoroutineLifecycle") // Each generation is a child of the gateway and closes with it.
    internal suspend fun mintSession(
        releaseEndpoint: List<suspend () -> Unit>,
        open: suspend (String, IrohConnectConfig, CoroutineScope) -> DirectAppServerDial,
    ): AppServerClientGeneration {
        val job = Job(scope.coroutineContext[Job])
        val closed = AtomicBoolean()
        var session: DirectAppServerDial? = null
        fun close(reason: String?) {
            if (!closed.compareAndSet(false, true)) return
            val detail = reason ?: "Iroh generation closed"
            val detach: suspend () -> Unit = { session?.close?.invoke(detail) }
            TransportTeardown(listOf(detach) + releaseEndpoint).close()
            job.cancel(CancellationException(detail))
        }

        var handedOff = false
        try {
            val ticket = IrohChannelTransport.normalizeIrohAddress(config.baseShimUrl)
            val dial = open(ticket, config, CoroutineScope(scope.coroutineContext + job))
            session = dial
            job.invokeOnCompletion { close(it?.message) }
            job.ensureActive()
            currentCoroutineContext().ensureActive()
            hostCapabilities = dial.hostCapabilities
            return AppServerClientGeneration(dial.client, dial.connectionState, ::close).also { handedOff = true }
        } catch (refused: IrohAuthFailure) {
            throw AppServerAuthenticationException(refused.message ?: "Iroh authentication failed", refused)
        } finally {
            if (!handedOff) close("Iroh generation did not open")
        }
    }
}
