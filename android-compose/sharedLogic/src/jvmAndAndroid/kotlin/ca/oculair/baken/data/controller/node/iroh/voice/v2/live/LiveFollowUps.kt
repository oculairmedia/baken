package ca.oculair.baken.data.controller.node.iroh.voice.v2.live

import ca.oculair.baken.data.messaging.AgentMessageClientId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.backend.port.BackendCall
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.FollowUpAdmission
import ca.oculair.baken.data.voice.responder.VoiceChatRow
import ca.oculair.baken.data.voice.responder.VoiceChatState
import ca.oculair.baken.data.voice.responder.VoiceConversationKey
import ca.oculair.baken.data.voice.responder.VoiceRowKey
import ca.oculair.baken.data.voice.responder.VoiceRowKind
import ca.oculair.baken.data.voice.responder.VoiceRunId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.charset.CharacterCodingException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The agent's unprompted follow-ups on a live (duplex) call, handed to the plugin as `followup.say` (contract section 7,
 * `host_followup`). The call's own conversation is read from [frames], the App Server feed the call's delegations already
 * use (no polling, no second inbox), and the rows go through the same [FollowUpAdmission] the cascade's voice loop uses: the
 * call's own agent and conversation, written during the call, assistant text only, envelopes stripped, the first sentences,
 * once per row and never the same words twice.
 *
 * What counts as asked for: a run the App Server says consumed an input the call or the person sent (the voice's delegation,
 * the call's journal entry, a typed line). Only a run whose every input is an agent-to-agent delivery (the mailbox notice,
 * [AgentMessageClientId]) is unprompted; a run the server never attributed is not known to be unprompted and is not spoken.
 *
 * Nothing is sent to a call that did not negotiate `host_followup`, while [mayRead] says the peer may not read the chat, past
 * the contract's [MAX_PER_CALL], or after [stop]. A follow-up the transport cannot send is dropped and logged: it never ends the
 * call. One instance serves one call.
 */
internal class LiveFollowUps(
    private val backend: BackendCall,
    private val agent: AgentId,
    private val conversation: ConversationId,
    private val frames: Flow<AppServerReceivedFrame>,
    private val mayRead: () -> Boolean,
    private val settle: Duration = SETTLE,
    private val clock: Clock = Clock.System,
) {
    private val rows = ConversationRows(VoiceConversationKey("${agent.value}/${conversation.value}"))
    private val state = MutableStateFlow(rows.state())
    private var job: Job? = null
    @Volatile private var stopped = false
    private var sent = 0

    /** Starts reading the call's conversation in [scope]; a call that did not name `host_followup` reads nothing. */
    fun start(scope: CoroutineScope) {
        if (EXTENSION !in backend.extensions || job != null) return
        val admission = FollowUpAdmission(state.value, clock.now(), agent.value)
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    frames.collect { received -> if (rows.fold(received.frame, agent, conversation)) state.value = rows.state() }
                }
                offers(admission).collect(::say)
            }
        }
    }

    /** The call ended: nothing more is read or sent. */
    fun stop() {
        stopped = true
        job?.cancel()
    }

    /** As in the cascade: complete rows at once, the last row once the conversation stayed unchanged for [settle]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun offers(admission: FollowUpAdmission): Flow<VoiceText> = state.transformLatest { current ->
        admission.ready(current, settled = false).forEach { emit(it) }
        delay(settle)
        admission.ready(current, settled = true).forEach { emit(it) }
    }

    private suspend fun say(text: VoiceText) {
        if (!mayStillSay()) return
        val words = capped(text.value)
        if (words.isBlank()) return
        sent += 1
        Telemetry.event(TAG, "live.followUp", "n" attr sent, "chars" attr words.length)
        send(BackendEvent(type = BackendEventType.FOLLOWUP_SAY, followupId = "followup_$sent", text = words))
    }

    /** The call still takes follow-ups: not over, under the contract's per-call limit, and the peer may read the chat. */
    private fun mayStillSay(): Boolean {
        if (stopped) return false
        if (sent >= MAX_PER_CALL) return false
        return mayRead()
    }

    /** Sends [event]; one the transport cannot encode is dropped and logged, so a bad follow-up never ends the call. */
    private suspend fun send(event: BackendEvent) {
        try {
            backend.send(event)
        } catch (failure: CharacterCodingException) {
            Telemetry.event(
                TAG, "live.followUpDropped", "n" attr sent, "error" attr failure::class.simpleName.orEmpty(),
                level = Telemetry.Level.WARN,
            )
        }
    }

    internal companion object {
        /** How long the conversation stays unchanged before its last row counts as complete (the cascade's default). */
        val SETTLE = 3.seconds

        /** The contract's longest follow-up. */
        const val MAX_CHARS = 280

        /** The contract's most follow-ups per call (section 7, `host_followup`): the host sends no more. */
        const val MAX_PER_CALL = 256

        const val EXTENSION = "host_followup"
        private const val TAG = "VoiceLive"

        /** [text] within [MAX_CHARS], cut at a word when it must be cut (one long sentence is still the agent's words). */
        fun capped(text: String): String {
            val trimmed = text.trim()
            if (trimmed.length <= MAX_CHARS) return trimmed
            val head = whole(trimmed.take(MAX_CHARS - 1))
            val cut = head.lastIndexOf(' ').takeIf { it > MAX_CHARS / 2 } ?: head.length
            return head.take(cut).trimEnd(' ', ',', ';', ':') + "…"
        }

        /** [head] without a trailing high surrogate: a cut never splits a pair, whose lone half no transport can encode. */
        private fun whole(head: String): String = if (head.lastOrNull()?.isHighSurrogate() == true) head.dropLast(1) else head
    }
}

/**
 * The call's conversation as the voice responder sees it, folded from App Server frames: one row per message (its `otid`,
 * else its `id`), the run each row belongs to, and [VoiceChatState.startedRuns] holding every run something other than an
 * agent-to-agent delivery started. A row is published only once its run is attributed. Single reader.
 */
private class ConversationRows(private val key: VoiceConversationKey) {
    private val order = LinkedHashMap<String, Row>()
    private val prompted = mutableMapOf<ClientMessageId, MutableSet<VoiceRunId>>()
    private val unprompted = mutableSetOf<VoiceRunId>()

    private class Row(val kind: VoiceRowKind, val run: VoiceRunId?, var text: String)

    /** Folds [frame] in when it is the call's conversation's; true when the state changed. */
    fun fold(frame: AppServerInboundFrame, agent: AgentId, conversation: ConversationId): Boolean {
        val scope = frame.runtime ?: return false
        if (scope.agentId != agent.value || scope.conversationId != conversation.value) return false
        return when (frame) {
            is AppServerInboundFrame.UpdateLoopStatus -> attribute(frame.loopStatus.clientMessageIdsByRunId)
            is AppServerInboundFrame.StreamDelta -> frame.subagentId == null && message(frame.delta)
            else -> false
        }
    }

    fun state(): VoiceChatState {
        val known = prompted.values.flatten().toSet() + unprompted
        val shown = order.entries.filter { it.value.run in known }.map { (id, row) ->
            VoiceChatRow(VoiceRowKey(id), row.kind, VoiceText(row.text), runId = row.run)
        }
        return VoiceChatState(conversation = key, rows = shown, startedRuns = prompted.mapValues { it.value.toSet() })
    }

    /** Every run of one loop status is recorded (none skipped once one changed the state); true when any was new. */
    private fun attribute(runs: Map<String, List<String>>): Boolean = runs.map { (run, ids) -> classify(run, ids) }.contains(true)

    /**
     * Records which inputs [run] consumed: unprompted when every input is an agent-to-agent delivery, else started by each of
     * its inputs. True when that was not known yet.
     */
    private fun classify(run: String, ids: List<String>): Boolean {
        if (run.isBlank() || ids.isEmpty()) return false
        val id = VoiceRunId(run)
        if (ids.all { AgentMessageClientId.decode(it) != null }) return unprompted.add(id)
        return ids.map { prompted.getOrPut(ClientMessageId(it)) { mutableSetOf() }.add(id) }.contains(true)
    }

    private fun message(delta: JsonElement): Boolean {
        val body = delta as? JsonObject ?: return false
        val type = body.string("message_type") ?: return false
        val id = body.string("otid") ?: body.string("id") ?: return false
        val text = textOf(body["content"]) ?: textOf(body["text"]).orEmpty()
        val row = order.getOrPut(id) { Row(kindOf(type), body.string("run_id")?.let(::VoiceRunId), "") }
        // A frame stamped with `text_seq` carries the whole text so far (the timeline's rule); any other the next piece.
        row.text = if (cumulative(body)) text else row.text + text
        return true
    }

    private fun cumulative(body: JsonObject): Boolean = ((body["text_seq"] as? JsonPrimitive)?.longOrNull ?: 0L) > 0L

    private fun kindOf(type: String): VoiceRowKind = when (type) {
        "assistant_message" -> VoiceRowKind.ASSISTANT_TEXT
        "user_message" -> VoiceRowKind.USER
        "error_message" -> VoiceRowKind.ERROR
        else -> VoiceRowKind.OTHER
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)

    private fun textOf(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.joinToString("") { part ->
            ((part as? JsonObject)?.takeIf { it.string("type") == "text" }?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
        else -> null
    }
}
