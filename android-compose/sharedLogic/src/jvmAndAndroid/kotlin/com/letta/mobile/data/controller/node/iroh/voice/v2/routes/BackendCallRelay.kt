package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.live.DelegationPhase
import com.letta.mobile.data.controller.node.iroh.voice.v2.live.DelegationResult
import com.letta.mobile.data.controller.node.iroh.voice.v2.live.Delegations
import com.letta.mobile.data.controller.node.iroh.voice.v2.live.LiveVoiceBridge
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.backend.port.BackendCall
import com.letta.mobile.data.voice.backend.port.ToolCallId
import com.letta.mobile.data.voice.backend.relay.BackendToClient
import com.letta.mobile.data.voice.backend.relay.ClientToBackend
import com.letta.mobile.data.voice.backend.timing.StageScope
import com.letta.mobile.data.voice.backend.timing.StageTelemetry
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.ToolErrorCode
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.ItemPhase
import com.letta.mobile.data.voice.host.v2.live.ItemType
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What one relayed call is about, so its work (delegations) goes to the right agent and chat. */
internal class RelayedCallTarget(
    val call: VoiceCallId,
    val agent: AgentId,
    val conversation: ConversationId,
    val backend: String,
)

/**
 * One call between the device and a backend plugin, in both directions, through the port only. A device frame is a Realtime
 * live event (the client protocol is unchanged): it is decoded, dropped when the device may not send it (a tool output) and
 * translated to the contract event the plugin reads. A plugin event is stamped into the stage telemetry, a `tool.call` is
 * delegated to the real agent and answered with `tool.result` or `tool.error`, and every other event becomes the Realtime frames the
 * device reads, each offered to [admit] first (the opening filter and the first-response telemetry the relay always had; a
 * false drops the frame). Delegation rows bypass [admit], as they always did. Not thread-safe: [fromDevice] has one caller and
 * [fromBackend] has one caller.
 */
internal class BackendCallRelay(
    private val backend: BackendCall,
    target: RelayedCallTarget,
    scope: CoroutineScope,
    turns: VoiceTurns?,
    private val toDevice: suspend (String) -> Unit,
    private val admit: (String) -> Boolean,
) {
    private val toClient = BackendToClient(target.call)
    private val stages = StageTelemetry(StageScope(target.backend, target.call.value))
    private val delegations = Delegations(
        scope, target.agent, target.conversation, turns,
        { id, result -> answer(id, result) },
        { id, phase -> toDevice(LiveVoiceBridge.encode(delegationRow(id, phase))) },
    )

    /** Sends the device's [raw] frame to the backend as a contract event, when it has one a device may send. */
    suspend fun fromDevice(raw: String) {
        val event = LiveVoiceBridge.decode(raw) ?: return
        ClientToBackend.translate(event)?.let { backend.send(it) }
    }

    /** Handles one plugin [event]: stage stamp, delegation, or the device frames it stands for. */
    suspend fun fromBackend(event: BackendEvent) {
        stages.observe(event)
        if (event.type == BackendEventType.TOOL_CALL) return delegate(event)
        for (live in toClient.translate(event)) {
            val raw = LiveVoiceBridge.encode(live)
            if (admit(raw)) toDevice(raw)
        }
    }

    /** Stops delegated work: the call is over. */
    fun cancel() = delegations.cancel()

    private suspend fun delegate(event: BackendEvent) {
        val id = event.callId?.takeIf(CALL_ID::matches)?.let(::ToolCallId) ?: return
        // A call the model made inside a hidden opening is hidden with it, as the relay always did.
        if (!admit(hiddenAware(id))) return
        val request = (event.arguments?.get(REQUEST) as? JsonPrimitive)?.takeIf { it.isString }?.content
        delegations.request(id, request)
    }

    /** The frame the opening filter knows a delegation by. */
    private fun hiddenAware(id: ToolCallId): String = buildJsonObject {
        put("type", DELEGATE_FRAME)
        put("name", DELEGATE_NAME)
        put("call_id", id.value)
    }.toString()

    private suspend fun answer(id: ToolCallId, result: DelegationResult) {
        val reply = when (result) {
            is DelegationResult.Text -> BackendEvent(type = BackendEventType.TOOL_RESULT, callId = id.value, text = result.text)
            is DelegationResult.Failed -> BackendEvent(type = BackendEventType.TOOL_ERROR, callId = id.value, code = toolError(result.code))
        }
        backend.send(reply)
    }

    private fun toolError(code: String): ToolErrorCode =
        ToolErrorCode.entries.firstOrNull { "voice.${it.wire}" == code } ?: ToolErrorCode.DELEGATION_FAILED

    private fun delegationRow(id: ToolCallId, phase: DelegationPhase): LiveEvent {
        val item = LiveItem(
            id = "delegation_${id.value}", type = ItemType.FUNCTION_CALL, name = DELEGATE_NAME,
            phase = ItemPhase.entries.first { it.wire == phase.wire },
        )
        return LiveEvent(if (phase == DelegationPhase.CHECKING) LiveEventType.ITEM_CREATED else LiveEventType.ITEM_DONE, item = item)
    }

    private companion object {
        const val REQUEST = "request"
        const val DELEGATE_FRAME = "response.function_call_arguments.done"
        const val DELEGATE_NAME = "delegate_to_chat"
        val CALL_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
