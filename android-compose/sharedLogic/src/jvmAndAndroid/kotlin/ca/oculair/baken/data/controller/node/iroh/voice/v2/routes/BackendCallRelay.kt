package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.GateTarget
import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.LiveDelegationGate
import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.LiveLineJudge
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.DelegationPhase
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.LiveFollowUps
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.LiveVoiceBridge
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallJournal
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.backend.port.BackendCall
import ca.oculair.baken.data.voice.backend.port.ToolCallId
import ca.oculair.baken.data.voice.backend.relay.BackendToClient
import ca.oculair.baken.data.voice.backend.relay.ClientToBackend
import ca.oculair.baken.data.voice.backend.timing.StageScope
import ca.oculair.baken.data.voice.backend.timing.StageTelemetry
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.live.ItemPhase
import ca.oculair.baken.data.voice.host.v2.live.ItemType
import ca.oculair.baken.data.voice.host.v2.live.LiveEvent
import ca.oculair.baken.data.voice.host.v2.live.LiveEventType
import ca.oculair.baken.data.voice.host.v2.live.LiveItem
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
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
 * translated to the contract event the plugin reads. A plugin event is stamped into the stage telemetry and anchors the
 * plugin's clock to the host's ([anchor]), a `tool.call` is delegated to the real agent and answered with `tool.result` or
 * `tool.error` (its rows timed, [delegationRowStatus]), a final user line is offered to [judge] (the host's own delegation,
 * [LiveDelegationGate]), and every other event becomes the Realtime frames the device reads, each offered to [admit] first (the
 * opening filter and the first-response telemetry the relay always had; a false drops the frame). Delegation rows bypass
 * [admit], as they always did, and so does a reply speaking a host follow-up ([FollowUpReplies]): it is never the opening.
 * Not thread-safe: [fromDevice] has one caller and [fromBackend] has one caller.
 */
@Suppress("LongParameterList") // One optional slot per call collaborator (judge, journal, follow-ups, clock); each defaults to none.
internal class BackendCallRelay(
    private val backend: BackendCall,
    private val target: RelayedCallTarget,
    scope: CoroutineScope,
    turns: VoiceTurns?,
    private val toDevice: suspend (String) -> Unit,
    private val admit: (String) -> Boolean,
    judge: LiveLineJudge? = null,
    /** What the call said, kept for the agent's conversation; only what the device was shown is kept. */
    private val journal: VoiceCallJournal? = null,
    /** The agent's unprompted follow-ups, handed to the plugin while the call lasts (`host_followup`). */
    private val followUps: LiveFollowUps? = null,
    /** Whether the ready frame should report the missing initial snapshot to the device. */
    private val missingChatContext: () -> Boolean = { false },
    /** The relay's clock in milliseconds since the call's stream attached, for the host-side stamps; 0 when the caller keeps none. */
    private val hostMs: () -> Long = { 0L },
) {
    private val toClient = BackendToClient(target.call)
    private val stages = StageTelemetry(StageScope(target.backend, target.call.value))
    private val delegations = LiveDelegationGate(
        scope,
        GateTarget(target.agent, target.conversation, turns, ::delegationRowStatus),
        judge,
        backend::send,
        backend.answerProgress,
    )

    /** The replies that speak a host follow-up, which [admit] never sees. */
    private val followUpReplies = FollowUpReplies()

    /** Whether the one clock anchor of this call has been taken. */
    private var anchored = false

    /** When each running delegation's row said `checking`, on the host clock. */
    private val delegationStarted = HashMap<ToolCallId, Long>()

    init { followUps?.start(scope) }

    /** Sends the device's [raw] frame to the backend as a contract event, when it has one a device may send. */
    suspend fun fromDevice(raw: String) {
        val event = LiveVoiceBridge.decode(raw) ?: return
        ClientToBackend.translate(event)?.let { backend.send(it) }
    }

    /** Handles one plugin [event]: the clock anchor, the stage stamp, a delegation, or the device frames it stands for. */
    suspend fun fromBackend(event: BackendEvent) {
        anchor(event)
        stages.observe(event)
        if (event.type == BackendEventType.TOOL_CALL) return delegate(event)
        delegations.observe(event)
        followUpReplies.observe(event)
        // A follow-up's reply is the agent's own words the host asked for, never the opening: the opening filter does not see it.
        val shown: (String) -> Boolean = if (followUpReplies.covers(event)) { _ -> true } else admit
        var kept = false
        for (live in toClient.translate(event)) {
            val raw = LiveVoiceBridge.encode(withReadyContextStatus(live))
            // A hidden opening is not part of the call the person had, so it is not journaled either.
            if (!shown(raw)) continue
            toDevice(raw)
            // What the event said is the call's once the frame carrying it reached the device: a later frame of the same event
            // that fails to send (the response.done after a reply's words) does not take back words the person was shown.
            if (!kept && live.type !in CARRIES_NO_WORDS) {
                kept = true
                journal?.observe(event)
            }
        }
    }

    private fun withReadyContextStatus(live: LiveEvent): LiveEvent {
        if (live.type != LiveEventType.SESSION_CREATED) return live
        return if (missingChatContext()) live.copy(chatContextUnavailable = true) else live
    }

    /**
     * The one host reading of the plugin's clock, taken at the first plugin event that carries a `tMs`: the two stamps together
     * put every later plugin `tMs` on the host's clock, the only way a stage (plugin clock) and a device-visible moment
     * (host clock) can be compared. Recorded once per call; nothing but the event type, the ids and the two stamps.
     */
    private fun anchor(event: BackendEvent) {
        if (anchored) return
        val at = event.tMs ?: return
        anchored = true
        Telemetry.event(
            StageTelemetry.TAG, CLOCK_EVENT,
            "backend" attr target.backend, "callId" attr target.call.value, "event" attr event.type.wire,
            "atMs" attr hostMs(), "tMs" attr at,
        )
    }

    /**
     * The delegation row the device reads, timed on the host's clock: a `checking` row is remembered as the delegated line's
     * start, and the row that ends it reports how long the line took from that start. A delegation refused before it started
     * (a `tool.error` with no rows at all) and one still running when the call ends are the two that no done row ever times.
     */
    private suspend fun delegationRowStatus(id: ToolCallId, phase: DelegationPhase) {
        when (phase) {
            DelegationPhase.CHECKING -> {
                // One clock reading serves both the remembered start and the logged one, so done minus started is the latency.
                val startedAt = hostMs()
                synchronized(delegationStarted) { delegationStarted[id] = startedAt }
                Telemetry.event(
                    DELEGATION_TAG, DELEGATION_EVENT, "callId" attr target.call.value, "toolCallId" attr id.value,
                    "origin" attr originOf(id), "phase" attr "started", "atMs" attr startedAt,
                )
            }
            DelegationPhase.READY, DelegationPhase.FAILED -> {
                val started = synchronized(delegationStarted) { delegationStarted.remove(id) }
                val now = hostMs()
                Telemetry.event(
                    DELEGATION_TAG, DELEGATION_EVENT, "callId" attr target.call.value, "toolCallId" attr id.value,
                    "origin" attr originOf(id), "phase" attr "done", "outcome" attr phase.wire,
                    "latencyMs" attr started?.let { now - it }, "atMs" attr now,
                )
            }
        }
        toDevice(LiveVoiceBridge.encode(delegationRow(id, phase)))
    }

    /** Whose delegation [id] is: the host's own (`host_`, contract section 7) or the model's tool call. */
    private fun originOf(id: ToolCallId): String =
        if (id.value.startsWith(LiveDelegationGate.HOST_PREFIX)) "host" else "model"

    /** Stops delegated work and follow-ups: the call is over. */
    fun cancel() {
        followUps?.stop()
        delegations.cancel()
    }

    private suspend fun delegate(event: BackendEvent) {
        // The `host_` prefix is the host's own (contract section 7): a plugin call id that uses it is not served.
        val id = event.callId?.takeIf { CALL_ID.matches(it) && !it.startsWith(LiveDelegationGate.HOST_PREFIX) }?.let(::ToolCallId) ?: return
        // A call the model made inside a hidden opening is hidden with it, as the relay always did.
        if (!admit(hiddenAware(id))) return
        val request = (event.arguments?.get(REQUEST) as? JsonPrimitive)?.takeIf { it.isString }?.content
        delegations.modelCall(id, request)
    }

    /** The frame the opening filter knows a delegation by. */
    private fun hiddenAware(id: ToolCallId): String = buildJsonObject {
        put("type", DELEGATE_FRAME)
        put("name", DELEGATE_NAME)
        put("call_id", id.value)
    }.toString()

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

        /** The tag and event of the one clock anchor, beside the stage events of the same tag. */
        const val CLOCK_EVENT = "live.clock"

        /** The tag and event of a delegated line's rows, timed from `checking` to the row that ends it. */
        const val DELEGATION_TAG = "VoiceLive"
        const val DELEGATION_EVENT = "live.delegation"
        val CALL_ID = Regex("[A-Za-z0-9_-]{1,128}")

        /** Frames that come before an event's words and say nothing of them: a reply's audio. */
        val CARRIES_NO_WORDS = setOf(LiveEventType.RESPONSE_AUDIO_DELTA, LiveEventType.RESPONSE_AUDIO_DONE)
    }
}

/**
 * The replies of one call that speak a host follow-up (`reply.started` echoing `followup_id`, contract section 7): their response
 * and item ids, so every later event of such a reply is known as one too.
 */
private class FollowUpReplies {
    private val responses = mutableSetOf<String>()
    private val items = mutableSetOf<String>()

    fun observe(event: BackendEvent) {
        if (event.type != BackendEventType.REPLY_STARTED || event.followupId == null) return
        event.responseId?.let(responses::add)
        event.itemId?.let(items::add)
    }

    fun covers(event: BackendEvent): Boolean = known(event.responseId, responses) || known(event.itemId, items)

    private fun known(id: String?, ids: Set<String>): Boolean = id != null && id in ids
}
