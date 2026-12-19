package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.model.process.ProcessId

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.isMonitorNotFound
import ca.oculair.baken.data.transport.ChannelTransportDefaults
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.TransportFrameEvent
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Re-evaluate on each connection because a replacement host can advertise different capabilities. */
internal fun IChannelTransport.legacyRunRecovery(): Flow<Boolean> = state.map { current ->
    current is ChannelTransportState.Connected &&
        (activeTurnEvents == null || !ConversationFeedWire.supportsLiveFeed(hostCapabilities))
}

/**
 * Cross-platform transport surface used by repositories, chat bridges, and
 * desktop/runtime adapters. Platform modules own the concrete socket/client
 * implementation.
 */
interface IChannelTransport {
    /** Present only when this captured transport can observe and abort exact turns authoritatively. */
    val activeTurnEvents: RuntimeTurnEventSource? get() = null
    /** Runtime snapshots from the current connection; empty on transports without native status. */
    val deviceStatuses: StateFlow<Map<ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope,
        ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame>>
        get() = MutableStateFlow(emptyMap())
    /** Host toolset choices and confirmed preferences for this connection, scoped by runtime. */
    val toolsetStates: StateFlow<Map<ca.oculair.baken.data.toolsets.ToolsetRuntime, ca.oculair.baken.data.toolsets.ToolsetState>>
        get() = ca.oculair.baken.data.toolsets.EmptyToolsets
    val state: StateFlow<ChannelTransportState>
    val events: SharedFlow<ServerFrame>
    val frameEvents: SharedFlow<TransportFrameEvent>

    /**
     * True only while this transport owns a live,
     * non-terminal chat turn FOR [conversationId].
     *
     * Turn ownership is per conversation: two conversations can stream
     * concurrently, and a turn on one must never report presence on another.
     * Every presence consumer that renders a per-conversation surface (thinking
     * indicator, send button, streaming state) MUST use this keyed query —
     * an unscoped read bleeds one conversation's work onto every open surface.
     */
    fun hasActiveChatTurn(conversationId: String): Boolean = false

    /**
     * True while this transport owns ANY live, non-terminal
     * chat turn, on any conversation. Deliberately named so it can never be
     * mistaken for the conversation-scoped [hasActiveChatTurn]. Only correct for
     * transport-wide questions ("is this connection doing anything at all"),
     * never for rendering a single conversation's presence.
     */
    val hasAnyActiveChatTurn: Boolean get() = false

    suspend fun connect(
        baseShimUrl: String,
        token: String,
        deviceId: String,
        clientVersion: String,
    )

    fun send(
        agentId: String,
        conversationId: String,
        text: String,
        otid: String? = null,
        contentParts: JsonArray? = null,
        startNewConversation: Boolean = false,
    ): Boolean

    /**
     * Delivers plain text to an already-owned active turn without starting or replacing a turn.
     * Null means there is no active turn or the transport does not support steering.
     * In either case nothing was submitted and the ordinary admission path remains available.
     */
    suspend fun steerActiveTurn(
        target: SteeringTarget,
        text: String,
        otid: String,
    ): ActiveTurnSteeringOutcome? = null

    /**
     * Stops [conversationId]'s active turn, and only that turn. Null when the conversation has no
     * active turn here. Otherwise the turn stops rendering output at once, and the returned value
     * completes with how the Stop ended, within the transport's bounded terminal wait.
     */
    fun cancel(conversationId: String): Deferred<TurnStopOutcome>?
    fun bye(): Boolean
    suspend fun disconnect()

    /**
     * Replay + live-tail a Run's frame log starting after [cursor].
     */
    fun subscribe(runId: String, cursor: Long = 0L): Boolean

    /**
     * The feature capabilities the connected host advertised (Iroh `auth_response`),
     * empty while disconnected or for a transport without such a handshake.
     */
    /** Opens the host's separate live voice connection, when supported. */
    suspend fun openLiveVoiceStream(alpn: String): ca.oculair.baken.data.voice.host.client.LiveVoiceStream? = null

    /** Feature IDs advertised by the connected host, or empty when no capabilities are available. */
    val hostCapabilities: Set<String> get() = emptySet()

    /**
     * The node id (hex) of the Iroh host this transport is connected to, null while
     * disconnected or for a transport that has no host node.
     */
    val hostNodeId: String? get() = null

    suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse =
        error("admin_rpc is not supported by this transport")

    /**
     * A streamed `admin_rpc` on a request stream of its own: every frame the host writes on it, as
     * JSON objects in order (`admin_rpc_stream` frames, then the final `admin_rpc_response`), ending
     * after the final response. The request's send half stays open while collecting; stopping the
     * collection before the final response cancels the request on the host (an `admin_rpc_cancel`
     * frame, then the send half is finished). A transport without streamed requests fails at once.
     */
    fun adminRpcStream(method: String, params: JsonObject): Flow<JsonObject> =
        flow { error("streamed admin_rpc is not supported by this transport") }

    suspend fun sendCronList(
        agentId: String? = null,
        conversationId: String? = null,
        timeoutMs: Long = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
    ): ServerFrame.CronListResponse

    suspend fun sendCronAdd(
        agentId: String,
        name: String,
        description: String,
        prompt: String,
        recurring: Boolean,
        cron: String? = null,
        every: String? = null,
        at: String? = null,
        timezone: String? = null,
        conversationId: String? = null,
        timeoutMs: Long = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
    ): ServerFrame.CronAddResponse

    suspend fun sendCronGet(
        taskId: String,
        timeoutMs: Long = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
    ): ServerFrame.CronGetResponse

    suspend fun sendCronDelete(
        taskId: String,
        timeoutMs: Long = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
    ): ServerFrame.CronDeleteResponse

    suspend fun sendCronDeleteAll(
        agentId: String,
        timeoutMs: Long = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
    ): ServerFrame.CronDeleteAllResponse

    suspend fun sendSubagentList(
        all: Boolean = false,
        timeoutMs: Long = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
    ): ServerFrame.SubagentListResponse

    suspend fun sendSubagentTodos(
        toolCallId: String,
        timeoutMs: Long = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
    ): ServerFrame.SubagentTodosResponse
}

/** Address captured before steering, independent of the foreground chat. */
data class SteeringTarget(
    /** Agent that owns the active turn. */
    val agentId: String,
    /** Conversation that admitted the original send. */
    val conversationId: String,
    /** Original local message ID, stable through promotion to a server run. */
    val ownerMessageId: String,
)

/** What the active turn acknowledged about a follow-up. */
sealed interface ActiveTurnSteeringOutcome {
    /** The host confirmed the input belongs to the already active turn. */
    data object Accepted : ActiveTurnSteeringOutcome
    /** The host definitely did not accept the input; normal queueing remains safe. */
    data object Rejected : ActiveTurnSteeringOutcome
    /** Delivery cannot be proven either way. Never replay this input automatically. */
    data class Unknown(
        /** Diagnostic describing why delivery could not be confirmed. */
        val reason: String,
    ) : ActiveTurnSteeringOutcome
}

interface RedialAwareChannelTransport {
    val redialWhileTurnActive: SharedFlow<RedialWhileTurnActive>
}

/** Optional provenance emitted when a bounded frame projection is detached. */
interface FrameCollectorOverflowAwareChannelTransport {
    val collectorOverflows: SharedFlow<FrameCollectorOverflowIncident>
    val frameCollectorConnectionGeneration: Long

    /** True only when [cancellation] was produced by this projection's overflow detach. */
    fun isFrameCollectorOverflowCancellation(
        subscriptionIdentity: String,
        cancellation: kotlinx.coroutines.CancellationException,
    ): Boolean
}

data class FrameCollectorOverflowIncident(
    val subscriptionId: Long,
    val subscriptionIdentity: String,
    val capacity: Int,
    val frameType: String,
    val conversationId: String,
    val connectionGeneration: Long = 0L,
)

/**
 * Transports that run an application-level liveness probe and
 * can be asked to run one RIGHT NOW.
 *
 * QUIC state cannot be trusted to notice a peer that vanished without a
 * CONNECTION_CLOSE; a periodic probe can, but its loop is unreliable while an
 * Android app is backgrounded (doze). Screen-resume coordinators call [probeNow]
 * so a returning user gets sub-second detection instead of waiting a full probe
 * interval on a connection that has been dead for hours.
 */
interface LivenessProbingChannelTransport {
    /** Runs one liveness probe immediately and restarts the periodic interval. */
    fun probeNow()
}

data class RedialWhileTurnActive(
    val agentId: String,
    val conversationId: String,
    val turnId: String,
    val runId: String,
    val connectionGeneration: Long = 0L,
)

/**
 * Stop one host-owned process, routed by its row's kind in the latest device-status snapshot.
 * The next host snapshot, rather than this acknowledgement, removes its row.
 *
 * An [ca.oculair.baken.data.transport.appserver.AGENT_TASK_PROCESS_KIND] row stops its dispatched
 * subagent — the child agent [resolve] names from the caller's subagent registry — through the
 * `subagent_agent_id` arm of the stop route, which the wrapper forwards as the App Server's
 * `subagent_stop` command. A row that resolves to no agent fails clearly instead of being sent to
 * the monitor arm, which the App Server could only answer "Monitor not found". Every other kind
 * stops through the monitor arm, where a not-found reply means the process is already absent and
 * completes the stop.
 */
suspend fun IChannelTransport.stopBackgroundProcess(
    runtime: ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope,
    processId: ProcessId,
    resolve: ca.oculair.baken.data.transport.appserver.AgentTaskResolver? = null,
) {
    val subagent = ca.oculair.baken.data.transport.appserver.agentTaskSubagentOrNull(
        deviceStatuses.value, runtime, processId, resolve,
    )
    val body = kotlinx.serialization.json.buildJsonObject {
        put("agent_id", kotlinx.serialization.json.JsonPrimitive(runtime.agentId))
        put("conversation_id", kotlinx.serialization.json.JsonPrimitive(runtime.conversationId))
        put("process_id", kotlinx.serialization.json.JsonPrimitive(processId.value))
        if (subagent != null) {
            put("subagent_agent_id", kotlinx.serialization.json.JsonPrimitive(subagent.value))
        }
    }
    val response = adminRpc("monitor.stop", "", body.toString())
    check(response.success || isMonitorNotFound(response.error)) {
        response.error ?: "Could not stop background process"
    }
}
