package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.runtime.TurnInputAcknowledgement
import ca.oculair.baken.data.runtime.TurnInputAcknowledgementListener
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/*
 * letta-mobile-qygvv.12: App Server protocol parity for turns the Iroh node runs for its clients.
 *
 * The node does not proxy a client's `input` to the App Server: it runs the turn through its own
 * engine and relays the engine's drafts as `stream_delta` frames. Before this, a client therefore
 * never saw `input_accepted`, `update_loop_status`, `update_queue` or `turn_finished`: its ack wait
 * timed out 30s after every send, and it could only end a turn on `stop_reason` plus the 1.5s
 * settle window while the node had already moved on. [IrohRelayedTurnProtocol] rebuilds those
 * frames from what the node's engine learned, in the App Server's own order.
 */

/** Wraps [fields] in the envelope every App Server event frame carries. */
internal fun protocolFrame(
    type: String,
    runtime: AppServerRuntimeScope,
    fields: JsonObject,
    eventSeq: Long?,
): JsonObject = buildJsonObject {
    put("type", type)
    put("runtime", AppServerProtocol.json.encodeToJsonElement(AppServerRuntimeScope.serializer(), runtime))
    if (eventSeq != null) put("event_seq", eventSeq)
    put("emitted_at", Instant.now().toString())
    put("idempotency_key", "iroh-$type-${UUID.randomUUID()}")
    fields.forEach { (key, value) -> put(key, value) }
}

/** The control-channel answer to an `input` that carried [requestId]. */
internal fun inputAcceptedFrame(
    requestId: String,
    runtime: AppServerRuntimeScope,
    ack: TurnInputAcknowledgement,
): String = buildJsonObject {
    put("type", "input_accepted")
    put("request_id", requestId)
    put("runtime", AppServerProtocol.json.encodeToJsonElement(AppServerRuntimeScope.serializer(), runtime))
    put("accepted", ack.accepted)
    ack.disposition?.let { put("disposition", it) }
    ack.error?.let { put("error", it) }
    ack.placementFields?.forEach { (name, value) -> put(name, value) }
}.toString()

/**
 * The control-channel refusal of an `input` that carried [requestId] when the placement gate starts no turn for it
 * (node-protocol-v1 N-4.6a): `input_accepted` with `accepted` false and the gate's [refusal] fields.
 */
internal fun placementRefusalFrame(
    requestId: JsonPrimitive,
    runtime: AppServerRuntimeScope,
    refusal: JsonObject,
): String = buildJsonObject {
    put("type", "input_accepted")
    put("request_id", requestId)
    put("runtime", AppServerProtocol.json.encodeToJsonElement(AppServerRuntimeScope.serializer(), runtime))
    put("accepted", false)
    refusal.forEach { (key, value) -> put(key, value) }
}.toString()

private val ENVELOPE_KEYS = setOf("type", "runtime", "event_seq", "emitted_at", "idempotency_key")

/** Input acknowledgement and queue updates only. Lifecycle belongs to the connection relay. */
internal class IrohRelayedTurnProtocol(
    val runtime: AppServerRuntimeScope,
    private val requestId: String?,
    val fanout: ConversationTurnFanout,
    private val writeControl: suspend (String) -> Unit,
    /** Runs once, right after an accepted ack (the observer user echo). */
    private val afterAccepted: suspend () -> Unit = {},
) {
    private val ackLock = Mutex()
    private var acknowledged = false
    /**
     * Where the post-turn queue relay runs (the node's turn host), so the
     * initiator's connection is not held for it. Null runs it before [relayTurn] returns (tests).
     */
    var postTurnScope: CoroutineScope? = null
    var lifecycle: HostLifecycle? = null

    /** Installed around the engine's collect so the engine's acceptance reaches [acknowledge]. */
    val listener = TurnInputAcknowledgementListener { ack -> acknowledge(ack) }.also { it.relaysInput = true }

    /** Answers the input once. Later calls are no-ops, so the first known outcome wins. */
    suspend fun acknowledge(ack: TurnInputAcknowledgement) {
        val first = ackLock.withLock { (!acknowledged).also { acknowledged = true } }
        if (!first) return
        Telemetry.event(
            "IrohNode", "input.ack",
            "conversationId" attr runtime.conversationId,
            "accepted" attr ack.accepted,
            "disposition" attr (ack.disposition ?: ""),
            "hasRequestId" attr (requestId != null),
        )
        requestId?.let { id -> writeControlSafely(inputAcceptedFrame(id, runtime, ack)) }
        if (ack.accepted) afterAccepted()
    }

    suspend fun beforeDraft(draft: RuntimeEventDraft) {
        val lifecycle = draft.payload as? RuntimeEventPayload.RunLifecycleChanged
        when (lifecycle?.status) {
            RuntimeRunStatus.Started -> Unit
            RuntimeRunStatus.Failed -> rejectInput(lifecycle.reason ?: "turn failed")
            else -> acknowledge(TurnInputAcknowledgement.Started)
        }
    }

    suspend fun afterDraft(draft: RuntimeEventDraft) {
        (draft.payload as? RuntimeEventPayload.ExternalTransportFrame)?.let { forwardQueueSnapshot(it) }
    }

    suspend fun rejectInput(errorText: String) = acknowledge(TurnInputAcknowledgement.rejected(errorText))

    suspend fun onTurnError(errorText: String) = rejectInput(errorText)

    /** Re-wraps an upstream `update_queue` for this runtime with the initiator's own envelope. */
    private suspend fun forwardQueueSnapshot(frame: RuntimeEventPayload.ExternalTransportFrame) {
        val raw = runCatching { AppServerProtocol.json.parseToJsonElement(frame.body).jsonObject }.getOrNull() ?: return
        if ((raw["type"] as? JsonPrimitive)?.contentOrNull != "update_queue") return
        val fields = JsonObject(raw.filterKeys { it !in ENVELOPE_KEYS })
        fanout.writeInitiatorProtocolFrame("update_queue", fields)
    }

    suspend fun forwardServerFrame(frame: TapFrame) {
        if (frame.type != TapFrame.UPDATE_QUEUE) return
        fanout.writeInitiatorProtocolFrame(TapFrame.UPDATE_QUEUE, JsonObject(frame.raw.filterKeys { it !in ENVELOPE_KEYS }))
    }

    private suspend fun writeControlSafely(frame: String) {
        try {
            writeControl(frame)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Telemetry.event(
                "IrohNode", "input.ack_write_failed",
                "conversationId" attr runtime.conversationId,
                "error" attr (error.message ?: error.toString()),
                level = Telemetry.Level.WARN,
            )
        }
    }

}

/**
 * Runs [command] through [controller] and relays every draft to the [protocol]'s fanout, adding
 * the App Server frames around them. [onFailure] handles an exception out of the collector, after
 * an input that never got its ack is answered `accepted:false` (busy rejection, input failure).
 *
 * the terminal is written only once the engine's flow has ended (see
 * [OrderedTurnRelay]), so `turn_finished` is the last frame of the turn itself.
 *
 * the App Server's own tail (its terminal delta, idle loop status and
 * `turn_finished`) is relayed from a [ServerFrameTap] opened before the input goes out, and after
 * the turn the conversation's queue updates keep reaching the initiator. That post-turn relay runs
 * on the protocol's [IrohRelayedTurnProtocol.postTurnScope] when set (the node's turn host),
 * otherwise before this returns.
 */
internal suspend fun relayTurn(
    controller: AppServerController,
    command: TurnCommand,
    protocol: IrohRelayedTurnProtocol,
    onFailure: suspend (Throwable) -> Unit,
) = coroutineScope {
    val postTurnScope = protocol.postTurnScope
    val runtime = protocol.runtime
    val frames = controller.observeRuntimeFrames()?.filter { it.frame.runtime?.sameRuntimeAs(runtime) == true }
    val tap = ServerFrameTap.open(frames, postTurnScope ?: this)
    var tapHandedOff = false
    val input = (command.input as? TurnInput.UserMessage)?.localMessageId?.let(::MessageId)
    val release = protocol.lifecycle?.hold(runtime, input)
    try {
        val relay = OrderedTurnRelay(protocol.fanout, protocol, tap)
        val collected = runCatching {
            withContext(protocol.listener) {
                controller.runTurn(command).collect { draft -> relay.relay(draft) }
            }
        }
        val released = runCatching { relay.releaseHeldTerminal() }
        withContext(NonCancellable) { release?.invoke() }
        val error = collected.exceptionOrNull() ?: released.exceptionOrNull()
        if (error == null) {
            tapHandedOff = relayQueueAfterTurn(tap, protocol, postTurnScope)
            return@coroutineScope
        }
        if (error !is CancellationException) {
            runCatching { withContext(NonCancellable) { protocol.rejectInput(error.message ?: error.toString()) } }
        }
        onFailure(error)
    } finally {
        if (!tapHandedOff) tap?.close()
        withContext(NonCancellable) { release?.invoke() }
    }
}

/** Whether this scope names the same agent and conversation as [other]. */
internal fun AppServerRuntimeScope.sameRuntimeAs(other: AppServerRuntimeScope): Boolean =
    agentId == other.agentId && conversationId == other.conversationId

/** Returns true when the post-turn relay took over closing [tap]. */
private suspend fun relayQueueAfterTurn(
    tap: ServerFrameTap?,
    protocol: IrohRelayedTurnProtocol,
    postTurnScope: CoroutineScope?,
): Boolean {
    tap ?: return false
    val relayQueue: suspend () -> Unit = {
        try {
            tap.relayQueueAfterTurn(POST_TURN_QUEUE_WINDOW_MS) { frame -> protocol.forwardServerFrame(frame) }
        } finally {
            tap.close()
        }
    }
    if (postTurnScope == null) {
        relayQueue()
    } else {
        postTurnScope.launch { relayQueue() }
    }
    return true
}

/** Runs this turn's post-turn queue relay on [host], not on the initiator's connection. */
internal fun IrohRelayedTurnProtocol.onHost(host: NodeTurnHost): IrohRelayedTurnProtocol =
    apply {
        postTurnScope = host.scope
        lifecycle = host.lifecycle
    }

/** How long after `turn_finished` the conversation's queue updates are still relayed. */
private const val POST_TURN_QUEUE_WINDOW_MS = 5_000L

internal suspend fun relayDraft(
    fanout: ConversationTurnFanout,
    protocol: IrohRelayedTurnProtocol,
    draft: RuntimeEventDraft,
) {
    val payload = draft.payload
    if (fanout.anyTerminalWritten && fanout.isTerminalLifecycle(payload)) {
        Telemetry.event(
            "IrohNode", "stream.terminal_duplicate_skipped",
            "agentId" attr draft.agentId?.value,
            "conversationId" attr draft.conversationId?.value,
        )
        return
    }
    protocol.beforeDraft(draft)
    // Before a failure/cancel terminal, close any dangling tool_calls
    // so the client never renders a tool_call without a return.
    if (fanout.isFailureOrCancelLifecycle(payload)) {
        fanout.flushOpenToolCalls()
    }
    fanout.onDraft(payload, draft.runId)
    protocol.afterDraft(draft)
}

/**
 * Input_accepted / loop status / turn_finished for the initiator.
 *
 * Live user-echo fanout. Before the assistant stream, [echo] goes out as a snapshot
 * `user_message` delta so OBSERVERS see the sender's prompt immediately, in order, ahead of
 * the reply. The initiator does NOT double-render: the echo carries the sender's otid
 * (== clientMsgId), which the reducer collapses against its optimistic Local row. It goes out
 * right after the accepted ack (the ack precedes every stream frame), and not at all for a
 * rejected input.
 */
internal fun relayedTurnProtocol(
    input: AppServerCommand.Input,
    fanout: ConversationTurnFanout,
    echo: RelayedUserEcho?,
    writeControl: suspend (String) -> Unit,
) = IrohRelayedTurnProtocol(
    runtime = input.runtime,
    requestId = input.requestId,
    fanout = fanout,
    writeControl = writeControl,
    afterAccepted = { echo?.let { runCatching { fanout.broadcastUserEcho(it.clientMessageId, it.text, it.contentParts) } } },
)

/** The sender's prompt, echoed to observers once its input is accepted. */
internal class RelayedUserEcho(val clientMessageId: String, val text: String, val contentParts: JsonArray?)

/** One relayed input's node-side state, for its failure path. */
internal class RelayedInputTurn(
    val input: AppServerCommand.Input,
    val clientMsgId: String?,
    val fanout: ConversationTurnFanout,
    val protocol: IrohRelayedTurnProtocol,
    val journal: TurnJournalWriter,
)

internal suspend fun remoteInputReply(
    host: NodeTurnHost,
    input: AppServerCommand.Input,
    refusal: JsonObject,
    enqueueReply: (String) -> Unit,
): String? {
    val remote = host.remoteInput?.send(input)
    val id = input.requestId ?: return null
    if (remote?.accepted == true) host.holderEnd?.let { endOf ->
        host.lifecycle.holder.holderAccepted(input, endOf) { enqueueReply(inputAcceptedFrame(id, input.runtime, remote)) }
        return null
    }
    return if (remote == null) placementRefusalFrame(JsonPrimitive(id), input.runtime, refusal)
    else inputAcceptedFrame(id, input.runtime, remote)
}

internal suspend fun NodeTurnHost.inputRefusal(input: AppServerCommand.Input, agent: AgentId): JsonObject? =
    placementRefusal(agent) ?: if (remoteInput?.handles(input) == true) JsonObject(emptyMap()) else null

internal suspend fun remoteStopRefusal(host: NodeTurnHost, abort: AppServerCommand.AbortMessage, requestId: String) =
    if (host.remoteInput?.refusesStop(AgentId(abort.runtime.agentId)) == true) {
        AppServerInboundFrame.AbortMessageResponse(requestId, abort.runtime, aborted = false, success = false, error = "not supported yet")
    } else null

internal typealias RemoteInputDispatcher =
    ca.oculair.baken.data.runtime.routing.RemoteInputDispatcher<AppServerCommand.Input, TurnInputAcknowledgement, AgentId>
