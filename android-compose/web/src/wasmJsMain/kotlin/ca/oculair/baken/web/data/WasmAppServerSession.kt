package ca.oculair.baken.web.data

import ca.oculair.baken.data.canvas.CanvasRelayDial
import ca.oculair.baken.data.chat.runtime.EnginePermissionModes
import ca.oculair.baken.data.chat.runtime.ChatGateway
import ca.oculair.baken.data.chat.runtime.PermissionModeGateway
import ca.oculair.baken.data.controller.fanout.AppServerRuntimeEventRouter
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.model.IrohServerAddress
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.model.isIrohBackendUrl
import ca.oculair.baken.data.repository.appserver.AppServerLocalAdminGateway
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcChatGateway
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.runtime.DurableTurnDelivery
import ca.oculair.baken.data.runtime.PermissionModeRegistry
import ca.oculair.baken.data.runtime.permissionGovernedTurnStackSpec
import ca.oculair.baken.data.runtime.attachTurnStack
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerTransport
import ca.oculair.baken.data.transport.appserver.AppServerWebSocketDial
import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.memory.memoryTimelineCoordinator
import ca.oculair.baken.data.transport.appserver.AppServerTimelineConnection
import ca.oculair.baken.data.transport.appserver.AppServerTimelineTransport
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import ca.oculair.baken.data.transport.appserver.openAppServerWebSocket
import ca.oculair.baken.web.iroh.IrohWasmAppServerTransport
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.milliseconds

internal class WasmAppServerSession(
    private val link: WasmAppServerLink,
    services: WasmAppServerServices,
) {
    private var coordinator: CanonicalTimelineCoordinator? = null
    private var disconnected = false

    fun timelines(requestId: (String) -> String): CanonicalTimelineCoordinator {
        check(!disconnected) { "Session ended" }
        return coordinator ?: memoryTimelineCoordinator(
            AppServerTimelineTransport(
                AppServerTimelineConnection(
                    turnEngine = engine,
                    events = client.events,
                    isConnected = isConnected,
                    admin = { method, params -> admin(method.value, params, requestId) },
                    agentIdFor = { appServerAdmin.getConversation(it).agentId },
                    backendId = BackendId("web-app-server"),
                ),
            ),
        ).also { coordinator = it }
    }

    val client: DefaultAppServerClient get() = link.client
    val graphClient = HistoryFirstClient(link.client)
    val isConnected: Flow<Boolean> get() = link.isConnected
    val failureReason: () -> String? get() = link.failureReason
    val label: String get() = link.label

    /** How this session reaches its host's canvas relay; null for a backend with none (ws://). */
    val canvasRelay: CanvasRelayDial? get() = link.canvasRelay
    val engine: AppServerTurnEngine = services.engine
    val router: AppServerRuntimeEventRouter = services.router
    val appServerAdmin: AppServerLocalAdminGateway = services.appServerAdmin
    private val turnStackModes: PermissionModeGateway? = services.permissionModes

    /**
     * An Iroh host's shared chat gateway over this session's channel, with the host's approval relay,
     * answers and mode chip ([bindIrohChat]); null over ws:// and before the session authenticated.
     */
    var irohChat: IrohAdminRpcChatGateway? = null
        private set

    /** The composer's mode chip: the Iroh host's over Iroh, this session's own turn stack over ws://. */
    val permissionModes: PermissionModeGateway? get() = irohChat ?: turnStackModes

    /**
     * The gateway the shared conversation owner lists and edits through: the Iroh host's [irohChat]
     * (the same instance), or over ws:// the App Server's own commands ([bindConversations]).
     */
    var conversations: ChatGateway? = null
        private set

    fun bindIrohChat(gateway: IrohAdminRpcChatGateway) {
        irohChat?.close()
        irohChat = gateway
        conversations = gateway
    }

    fun bindConversations(gateway: ChatGateway) {
        conversations = gateway
    }

    private fun releaseIrohChat() {
        // A queued answer stays in the durable outbox; the next session's gateway sends it.
        irohChat?.close()
        irohChat = null
        conversations = null
    }

    suspend fun admin(
        method: String,
        params: JsonObject,
        nextRequestId: (String) -> String,
    ): JsonElement? = bounded(REQUEST_TIMEOUT_MS, "$method timed out") {
        val response = client.adminRpc(
            AppServerCommand.AdminRpc(
                requestId = nextRequestId(method.substringAfterLast('.')),
                method = method,
                params = params,
            ),
        )
        check(response.success) { response.error ?: "$method failed" }
        response.result
    }

    /** Lend the authenticated Iroh link for one explicitly selected read. No turn stack or credential is copied. */
    internal suspend fun <T : Any> withSibling(
        primary: HostId,
        target: HostId,
        use: suspend CoroutineScope.(AppServerTransport, () -> Boolean) -> T?,
    ): T? {
        val owner = irohChat ?: return null
        return link.iroh?.withSibling(primary, target) { transport, current ->
            use(transport) { irohChat === owner && current() }
        }?.takeIf { irohChat === owner }
    }

    suspend fun close() {
        withContext(NonCancellable) {
            onTransportDisconnected()
            link.close()
        }
    }

    /** Lets go of everything this session holds over its link; [close] also ends the link. */
    internal suspend fun onTransportDisconnected() {
        withContext(NonCancellable) {
            disconnected = true
            coordinator?.revoke()
            coordinator = null
            graphClient.retire()
            link.iroh?.retireSibling()
            releaseIrohChat()
            router.detach()
        }
    }
}

/** One open connection to an App Server: its client, whether it is up, and how to end it. */
internal class WasmAppServerLink(
    val client: DefaultAppServerClient,
    val isConnected: Flow<Boolean>,
    /** Why the connection ended, when the transport knows (the Iroh binding does). */
    val failureReason: () -> String?,
    val label: String,
    val close: suspend () -> Unit,
    /** letta-mobile-ckmub.17.9: the host's canvas relay, from this connection's endpoint; Iroh only. */
    val canvasRelay: CanvasRelayDial? = null,
    val iroh: IrohWasmAppServerTransport? = null,
)

/** What a session serves on top of its [WasmAppServerLink]: its turn engine and the reads and writes it makes. */
internal class WasmAppServerServices(
    val engine: AppServerTurnEngine,
    val router: AppServerRuntimeEventRouter,
    /** The session's own App Server reads and writes (models, a conversation's record), as desktop's gateway makes them. */
    val appServerAdmin: AppServerLocalAdminGateway,
    /** letta-mobile-ckmub.17.2: the composer's mode chip over ws://; over Iroh the host's gateway carries it. */
    val permissionModes: PermissionModeGateway? = null,
)

internal suspend fun connectWasmAppServerSession(
    config: LettaConfig,
    scope: CoroutineScope,
    httpClient: HttpClient,
    modes: PermissionModeRegistry,
    nextRequestId: (String) -> String,
): WasmAppServerSession {
    val iroh = isIrohBackendUrl(config.serverUrl)
    val link = if (iroh) openIrohLink(config, scope) else openWebSocketLink(config, httpClient, scope)
    val router = AppServerRuntimeEventRouter()
    try {
        val services = attachServices(link, router, scope, TurnStackOptions(modes.takeIf { !iroh }, nextRequestId))
        return WasmAppServerSession(link, services)
    } catch (error: Throwable) {
        withContext(NonCancellable) {
            router.detach()
            link.close()
        }
        throw error
    }
}

/**
 * letta-mobile-ckmub.8: the address is read here (a ticket, a short URL or a bare id) so a bad one
 * fails with a message that says what is expected, and the browser binding only ever gets the
 * endpoint id it can dial (through the relay; direct UDP is not available in a browser).
 */
private suspend fun openIrohLink(config: LettaConfig, scope: CoroutineScope): WasmAppServerLink {
    val address = IrohServerAddress.parse(config.serverUrl)
    val transport = IrohWasmAppServerTransport.connect(address, scope)
    try {
        bounded(CONNECT_TIMEOUT_MS, "Connection timed out") { transport.isConnected.first { it } }
    } catch (error: Throwable) {
        withContext(NonCancellable) { transport.close() }
        throw error
    }
    return WasmAppServerLink(
        client = DefaultAppServerClient(transport, parentScope = scope),
        isConnected = transport.isConnected,
        failureReason = { transport.failureReason.value },
        label = "Iroh",
        close = transport::close,
        canvasRelay = CanvasRelayDial { transport.openCanvasRelay(HostId(address.endpointIdHex)) },
        iroh = transport.takeIf { config.accessToken.isNullOrBlank() },
    )
}

/**
 * letta-mobile-by4vm.110.6: the ws:// open desktop and Android share; it fails at once with the
 * socket's reason instead of waiting out the timeout.
 */
private suspend fun openWebSocketLink(config: LettaConfig, httpClient: HttpClient, scope: CoroutineScope): WasmAppServerLink {
    val connection = openAppServerWebSocket(
        AppServerWebSocketDial(resolveWebSocketUrl(config.serverUrl), config.accessToken),
        httpClient,
        scope,
    )
    return WasmAppServerLink(
        client = connection.client,
        isConnected = connection.connectionState.map { it.isReady },
        failureReason = { null },
        label = "WebSocket",
        close = { connection.close("closed") },
    )
}

/**
 * How a session's turn stack is built: [modes] (the persisted registry; ws:// only, as on desktop)
 * governs its turns and gives the composer a mode chip.
 */
private class TurnStackOptions(val modes: PermissionModeRegistry?, val nextRequestId: (String) -> String)

/** The turn stack over [link], routed by [router]. */
private fun attachServices(
    link: WasmAppServerLink,
    router: AppServerRuntimeEventRouter,
    scope: CoroutineScope,
    options: TurnStackOptions,
): WasmAppServerServices {
    val nextRequestId = options.nextRequestId
    val modes = options.modes
    val engine = router.attachTurnStack(
        link.client,
        scope,
        permissionGovernedTurnStackSpec(
            modes,
            requestIdFactory = { nextRequestId("turn") },
            durableDelivery = DurableTurnDelivery.chat(webTabTerminalConsumerId()),
        ),
    )
    return WasmAppServerServices(
        engine = engine,
        router = router,
        appServerAdmin = AppServerLocalAdminGateway(link.client, nextRequestId),
        permissionModes = modes?.let { EnginePermissionModes(engine, it) },
    )
}

internal suspend fun <T> bounded(timeoutMs: Long, message: String, block: suspend () -> T): T = try {
    withTimeout(timeoutMs.milliseconds) { block() }
} catch (timeout: TimeoutCancellationException) {
    throw IllegalStateException(message, timeout)
}

/** Auth capability the browser Iroh binding honours by reassembling `frame_part` sequences. */
internal const val FRAME_PART_CAPABILITY = "frame_part"

/**
 * The transport capabilities to advertise on auth for [serverUrl] (letta-mobile-yhq16). Over Iroh a
 * reply larger than 1 MiB, such as a full agent list, only arrives when the server may split it into
 * parts, which the browser binding reassembles. The WebSocket transport has no such framing.
 */
internal fun authCapabilitiesFor(serverUrl: String): List<String>? =
    if (isIrohBackendUrl(serverUrl)) {
        listOf(FRAME_PART_CAPABILITY, ca.oculair.baken.data.transport.ServerFrame.ConversationActivity.CAPABILITY)
    } else {
        null
    }

internal fun resolveWebSocketUrl(serverUrl: String): String {
    val trimmed = serverUrl.trim().removeSuffix("/")
    return when {
        trimmed.startsWith("ws://") || trimmed.startsWith("wss://") -> {
            val pathStart = trimmed.indexOf('/', startIndex = trimmed.indexOf("://") + 3)
            if (pathStart < 0) "$trimmed/ws" else trimmed
        }
        trimmed.startsWith("http://") -> "ws://${trimmed.removePrefix("http://")}/ws"
        trimmed.startsWith("https://") -> "wss://${trimmed.removePrefix("https://")}/ws"
        else -> error("Server URL must use iroh, http, https, ws, or wss")
    }
}

private const val CONNECT_TIMEOUT_MS = 15_000L
internal const val REQUEST_TIMEOUT_MS = 20_000L
