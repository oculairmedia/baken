package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeRunStatus
import com.letta.mobile.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * eaczz.4: fan a turn's frames out to EVERY viewer of the turn's conversation,
 * not just the initiator's stream.
 *
 * A [ConversationBroadcaster] is created per turn by [IrohNodeConnection]. It
 * owns the per-turn frame-shaping state that MUST be preserved exactly across
 * the fanout rewire (h30cy): the [OpenToolCallTracker] (dangling-tool_call
 * synthesis), the [CumulativeStreamText] accumulator, and the
 * terminal-duplicate-skip guard. It computes each cumulated + cm-stream-tagged
 * wire DELTA BODY ONCE (initiator-side) and hands it to every [ViewerHandle] in
 * [registry] for that conversation — INCLUDING the initiator's [selfViewer],
 * which is just one viewer. Each viewer re-wraps the body with ITS OWN
 * event_seq + idempotency_key ([ViewerHandle.writeBroadcastFrame]).
 *
 * Isolation guarantees:
 *  - Best-effort per viewer: a slow/dead observer's write failure is dropped and
 *    never blocks the initiator's turn (eaczz.6).
 *  - The initiator's [selfViewer] is always written even when the registry set
 *    is empty (no registry / not-yet-registered connection), so a turn never
 *    fails to reach its own initiator.
 *  - Mid-turn redial PARKING is INITIATOR-scoped (q71yi): only the initiator's
 *    frames are tracked, via [trackInitiatorFrame]; observers get no parking
 *    (they reconcile via message.list on reconnect). [trackInitiatorFrame] is
 *    invoked with the tagged delta body once per broadcast.
 */
internal class ConversationBroadcaster(
    private val registry: ConnectionRegistry?,
    private val selfViewer: ViewerHandle?,
    private val remoteEndpointId: String,
    private val trackInitiatorFrame: (String) -> Unit = {},
) {
    private val openToolCalls = OpenToolCallTracker()
    private val cumulativeText = CumulativeStreamText()
    private var terminalWritten = false

    /** True once a terminal lifecycle frame has been broadcast for this turn. */
    val hasWrittenTerminal: Boolean get() = terminalWritten

    /** Dangling tool_calls still open (test/telemetry). */
    fun openToolCallIds(): List<String> = openToolCalls.openIds()

    /**
     * Process one draft from `controller.runTurn(...)`, preserving terminal
     * dedup + dangling-flush ordering EXACTLY as the pre-fanout collect loop.
     * Returns true iff this draft produced a terminal frame.
     */
    suspend fun processDraft(
        runtime: AppServerRuntimeScope,
        payload: RuntimeEventPayload,
    ): Boolean {
        if (terminalWritten && payload.isTerminalLifecycle()) {
            Telemetry.event(
                "IrohNode", "stream.terminal_duplicate_skipped",
                "remoteEndpointId" to remoteEndpointId,
                "conversationId" to runtime.conversationId,
            )
            return false
        }
        // Before a failure/cancel terminal, close any dangling tool_calls so no
        // client renders a tool_call without a return.
        if (payload.isFailureOrCancelLifecycle()) {
            flushOpenToolCalls(runtime)
        }
        val wroteTerminal = writeDraft(runtime, payload)
        if (wroteTerminal) terminalWritten = true
        return wroteTerminal
    }

    /**
     * Fan a synthetic terminal `tool_return(status=error,"cancelled")` out for
     * every still-open tool_call, then clear them (8s45p). Runs before a
     * failure/abort terminal AND on the exception path.
     */
    suspend fun flushOpenToolCalls(runtime: AppServerRuntimeScope) {
        val openIds = openToolCalls.openIds()
        if (openIds.isEmpty()) return
        Telemetry.event(
            "IrohNode", "stream.dangling_tool_calls_synthesized",
            "remoteEndpointId" to remoteEndpointId,
            "count" to openIds.size,
        )
        openIds.forEach { toolCallId ->
            broadcastDelta(runtime, DanglingToolCallSynthesizer.cancelledToolReturnDelta(toolCallId))
            openToolCalls.close(toolCallId)
        }
    }

    /** Fan a synthesized error terminal out to every viewer (exception path). */
    suspend fun broadcastErrorTerminal(runtime: AppServerRuntimeScope, message: String) {
        broadcastDelta(
            runtime,
            buildJsonObject {
                put("message_type", "error_message")
                put("message", message)
            },
        )
        terminalWritten = true
    }

    private suspend fun writeDraft(
        runtime: AppServerRuntimeScope,
        payload: RuntimeEventPayload,
    ): Boolean {
        return when (payload) {
            // The controller hands us raw App Server wire frames here (usually
            // stream_delta). This is the real assistant stream path.
            is RuntimeEventPayload.RemoteStreamFrame -> {
                openToolCalls.observe(payload.body)
                val outgoing = cumulativeText.applyToRawFrame(payload.body)
                broadcastRawFrame(runtime, outgoing)
                rawFrameIsTerminal(outgoing)
            }
            is RuntimeEventPayload.ExternalTransportFrame -> {
                openToolCalls.observe(payload.body)
                val outgoing = cumulativeText.applyToRawFrame(payload.body)
                broadcastRawFrame(runtime, outgoing)
                rawFrameIsTerminal(outgoing)
            }
            // toolchip-live: engine-synthesized tool call/return frames.
            is RuntimeEventPayload.ToolCallObserved -> {
                val delta = buildJsonObject {
                    put("message_type", "tool_call_message")
                    put("tool_call", buildJsonObject {
                        put("tool_call_id", payload.toolCallId.value)
                        put("name", payload.toolName.value)
                        put("arguments", payload.argumentsJson ?: "{}")
                    })
                }
                openToolCalls.observe(delta.toString())
                broadcastDelta(runtime, delta)
                false
            }
            is RuntimeEventPayload.ToolReturnObserved -> {
                val delta = buildJsonObject {
                    put("message_type", "tool_return_message")
                    put("tool_call_id", payload.toolCallId.value)
                    put("status", if (payload.status == com.letta.mobile.runtime.ToolExecutionStatus.Failed) "error" else "success")
                    put("tool_return", payload.body)
                }
                openToolCalls.observe(delta.toString())
                broadcastDelta(runtime, delta)
                false
            }
            is RuntimeEventPayload.RunLifecycleChanged -> when (payload.status) {
                RuntimeRunStatus.Completed -> {
                    broadcastDelta(
                        runtime,
                        buildJsonObject {
                            put("message_type", "stop_reason")
                            put("stop_reason", payload.reason ?: "end_turn")
                        },
                    )
                    true
                }
                RuntimeRunStatus.Failed -> {
                    broadcastDelta(
                        runtime,
                        buildJsonObject {
                            put("message_type", "error_message")
                            put("message", payload.reason ?: "turn failed")
                        },
                    )
                    true
                }
                RuntimeRunStatus.Cancelled -> {
                    broadcastDelta(
                        runtime,
                        buildJsonObject {
                            put("message_type", "error_message")
                            put("message", payload.reason ?: "turn cancelled")
                            put("status", "cancelled")
                        },
                    )
                    true
                }
                else -> false
            }
            else -> false
        }
    }

    /**
     * Tag a synthesized delta ONCE (cm-stream/cm-reason, h30cy) then fan it out.
     */
    suspend fun broadcastDelta(runtime: AppServerRuntimeScope, delta: JsonObject) {
        broadcast(runtime, tagStreamDeltaForOptimisticDedup(delta))
    }

    /**
     * Extract the cm-stream-tagged inner delta body from a raw App Server
     * stream_delta frame and fan it out (the initiator's assistant stream). A
     * frame that is not a stream_delta with a parseable delta body is written
     * verbatim to the initiator's stream only (best-effort, never mangled).
     */
    private suspend fun broadcastRawFrame(runtime: AppServerRuntimeScope, rawFrame: String) {
        val tagged = retagStreamDeltaFrameForOptimisticDedup(rawFrame)
        val deltaBody = runCatching {
            val obj = AppServerProtocol.json.parseToJsonElement(tagged).jsonObject
            if (obj["type"]?.jsonPrimitive?.contentOrNull != "stream_delta") return@runCatching null
            obj["delta"]?.jsonObject
        }.getOrNull()
        if (deltaBody != null) {
            broadcast(runtime, deltaBody)
        } else {
            selfViewer?.let { viewer -> runCatching { viewer.writeFrame(tagged) } }
        }
    }

    /**
     * Fan an already-cumulated + cm-stream-tagged delta [body] out to every
     * viewer of the conversation (the initiator's selfViewer included), then
     * track it for INITIATOR-only redial parking.
     */
    private suspend fun broadcast(runtime: AppServerRuntimeScope, body: JsonObject) {
        val self = selfViewer
        val viewers = registry?.viewersFor(runtime.conversationId).orEmpty()
        val targets = if (self != null && self !in viewers) viewers + self else viewers
        targets.forEach { viewer ->
            runCatching { viewer.writeBroadcastFrame(runtime, body) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    Telemetry.event(
                        "IrohNode", "broadcast.viewer_failed",
                        "remoteEndpointId" to remoteEndpointId,
                        "viewerConnectionId" to viewer.connectionId,
                        "error" to (error.message ?: error.toString()),
                        level = Telemetry.Level.WARN,
                    )
                }
        }
        // INITIATOR-scoped parking (q71yi): observers get no parking.
        trackInitiatorFrame(body.toString())
    }

    private fun RuntimeEventPayload.isTerminalLifecycle(): Boolean =
        this is RuntimeEventPayload.RunLifecycleChanged &&
            (status == RuntimeRunStatus.Completed || status == RuntimeRunStatus.Failed || status == RuntimeRunStatus.Cancelled)

    private fun RuntimeEventPayload.isFailureOrCancelLifecycle(): Boolean =
        this is RuntimeEventPayload.RunLifecycleChanged &&
            (status == RuntimeRunStatus.Failed || status == RuntimeRunStatus.Cancelled)

    private fun rawFrameIsTerminal(rawFrame: String): Boolean = runCatching {
        val obj = AppServerProtocol.json.parseToJsonElement(rawFrame).jsonObject
        val delta = obj["delta"]?.jsonObject ?: obj
        when (delta["message_type"]?.jsonPrimitive?.contentOrNull) {
            "stop_reason", "loop_error", "error_message" -> true
            else -> false
        }
    }.getOrDefault(false)
}

/**
 * Per-turn cumulative-text accumulator for assistant/reasoning stream_delta
 * frames (h30cy). Streamed chunks are cumulated per otid/id/message_id so each
 * emitted frame carries the full text-so-far, matching the shim's behavior.
 */
internal class CumulativeStreamText {
    private val byKey = LinkedHashMap<String, String>()

    private fun textFrom(element: kotlinx.serialization.json.JsonElement?): String? {
        if (element == null) return null
        (element as? JsonPrimitive)?.contentOrNull?.let { return it }
        val array = element as? kotlinx.serialization.json.JsonArray ?: return null
        return array.joinToString("") { part ->
            runCatching {
                val obj = part.jsonObject
                if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                    obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                } else {
                    ""
                }
            }.getOrDefault("")
        }.takeIf { it.isNotEmpty() }
    }

    fun applyToRawFrame(rawFrame: String): String = runCatching {
        val obj = AppServerProtocol.json.parseToJsonElement(rawFrame).jsonObject
        if (obj["type"]?.jsonPrimitive?.contentOrNull != "stream_delta") return@runCatching rawFrame
        val delta = obj["delta"]?.jsonObject ?: return@runCatching rawFrame
        val messageType = delta["message_type"]?.jsonPrimitive?.contentOrNull ?: return@runCatching rawFrame
        if (messageType != "assistant_message" && messageType != "reasoning_message" && messageType != "hidden_reasoning_message") {
            return@runCatching rawFrame
        }
        val textKey = delta["otid"]?.jsonPrimitive?.contentOrNull
            ?: delta["id"]?.jsonPrimitive?.contentOrNull
            ?: delta["message_id"]?.jsonPrimitive?.contentOrNull
            ?: messageType
        val field = if (messageType == "assistant_message") "content" else "reasoning"
        val chunk = textFrom(delta[field])
            ?: textFrom(delta["content"])
            ?: textFrom(delta["text"])
            ?: return@runCatching rawFrame
        val existing = byKey[textKey].orEmpty()
        val cumulative = when {
            existing.isEmpty() -> chunk
            chunk.startsWith(existing) -> chunk
            existing.endsWith(chunk) -> existing
            else -> existing + chunk
        }.also { byKey[textKey] = it }
        val cumulativeDelta = buildJsonObject {
            delta.forEach { (key, value) -> if (key != field) put(key, value) }
            put(field, cumulative)
            if (messageType != "assistant_message" && !delta.containsKey("reasoning")) {
                put("reasoning", cumulative)
            }
        }
        buildJsonObject {
            obj.forEach { (key, value) -> if (key != "delta") put(key, value) }
            put("delta", cumulativeDelta)
        }.toString()
    }.getOrDefault(rawFrame)
}
