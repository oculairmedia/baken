package ca.oculair.baken.data.controller.node.iroh.voice.v2.live

import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceSteering
import ca.oculair.baken.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceReply
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.backend.port.ToolCallId
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal const val REQUEST_LIMIT = 8_192
internal const val REMINDER =
    "\n\n<system-reminder>You are on a live voice call right now. The caller hears your reply. " +
        "Keep it short. Do not start a call.</system-reminder>"

private fun liveRequest(text: String) = if (text.length + REMINDER.length <= REQUEST_LIMIT) text + REMINDER else text

/** The phases of the timeline row a delegation shows the person: checking, then ready or failed. */
internal enum class DelegationPhase(val wire: String) { CHECKING("checking"), READY("ready"), FAILED("failed") }

/** How a delegated turn ended: the agent's words, or the host's own code for why there are none. */
internal sealed interface DelegationResult {
    /**
     * The agent's reply, capped: [full] is the whole reply and [text] the part not yet sent as answer chunks (all of it when the
     * delegation streamed nothing).
     */
    class Text(val text: String, val full: String = text) : DelegationResult {
        override fun toString(): String = "Text(chars=${text.length}, fullChars=${full.length})"
    }

    /** The host code (`voice.busy`, `voice.delegation_timeout`, ...). */
    class Failed(val code: String) : DelegationResult
}

/**
 * The delegation of a model's tool call to the real agent, in the host's own types: one turn at a time to the originating
 * chat, each call id served once, at most [MAX_CALL_IDS] per call. [deliver] gets each call's [DelegationResult] and [status] its
 * timeline phases. Delegated work is a child of [scope] (the relay), not the node.
 *
 * With [chunk] (contract section 7, `tools.answer_progress`), each complete sentence of the agent's reply is offered to [chunk]
 * as soon as it arrives, as the next non-overlapping piece of the reply; the result then carries only what was not sent. [chunk]
 * answers false when the piece was not sent (the call was cancelled or interrupted): nothing more is offered for that delegation
 * and the rest goes in its result. Without [chunk] the whole reply comes in one result, as before. Chunks and result together
 * stay within [MAX_REPLY] characters.
 */
internal class Delegations(
    private val scope: CoroutineScope,
    private val agent: AgentId,
    private val conversation: ConversationId,
    private val turns: VoiceTurns?,
    private val deliver: suspend (ToolCallId, DelegationResult) -> Boolean,
    private val status: suspend (ToolCallId, DelegationPhase) -> Unit,
    private val chunk: (suspend (ToolCallId, String) -> Boolean)? = null,
) {
    private val seen = mutableSetOf<ToolCallId>()
    private var running: Job? = null

    @Volatile var active: ToolCallId? = null
        private set
    private var steering = VoiceSteering()

    suspend fun update(id: ToolCallId, text: String): Boolean {
        val session = steering
        return active == id && session.steer(text)
    }

    /** Serves [request] for call [id] unless that id was served already; refuses when busy, empty or over the cap. */
    suspend fun request(id: ToolCallId, request: String?) {
        when {
            id in seen -> Unit
            seen.size >= MAX_CALL_IDS -> deliver(id, DelegationResult.Failed(BUSY))
            else -> {
                seen.add(id)
                accept(id, request)
            }
        }
    }

    /** Cancels the running turn, if any. */
    fun cancel() { steering.close(); running?.cancel() }

    fun stop(id: ToolCallId) {
        if (active != id) return
        steering.explicitStop = true
        cancel()
        active = null
        running = null
    }

    private suspend fun accept(id: ToolCallId, request: String?) {
        when {
            running?.isCompleted == false -> deliver(id, DelegationResult.Failed(BUSY))
            request.isNullOrBlank() || request.length > REQUEST_LIMIT -> deliver(id, DelegationResult.Failed(INVALID_REQUEST))
            else -> start(id, request)
        }
    }

    private fun start(id: ToolCallId, request: String) {
        val session = VoiceSteering()
        steering = session
        active = id
        running = scope.launch(session) {
            try {
                status(id, DelegationPhase.CHECKING)
                val result = run(id, request)
                session.close()
                if (session === steering) active = null
                if (!deliver(id, result)) return@launch
                status(id, if (result is DelegationResult.Failed) DelegationPhase.FAILED else DelegationPhase.READY)
            } finally {
                session.close()
                if (session === steering) active = null
            }
        }
    }

    private suspend fun run(id: ToolCallId, text: String): DelegationResult = try {
        val session = steering
        val reply = StreamedReply(MAX_REPLY, chunk?.let { send -> { piece: String -> send(id, piece) } })
        withTimeoutOrNull(TIMEOUT_MS) { collectReply(text, reply) }
            ?: if (session.completedBeforeAck) reply.result() else DelegationResult.Failed("voice.delegation_timeout")
    } catch (refusal: VoiceV2Refusal) {
        DelegationResult.Failed(refusal.wire)
    }

    private suspend fun collectReply(text: String, reply: StreamedReply): DelegationResult {
        val submitter = turns ?: return DelegationResult.Failed("voice.upstream_unreachable")
        var finished: VoiceReply.Finished? = null
        submitter.submit(agent, conversation, VoiceTurnId("voice-delegation-${UUID.randomUUID()}"), liveRequest(text))
            .collect { event ->
                when (event) {
                    is VoiceReply.Text -> if (event.reset) reply.reset() else reply.append(event.text)
                    is VoiceReply.Finished -> finished = event
                }
            }
        if (finished?.failed != false) return DelegationResult.Failed("voice.delegation_failed")
        return reply.result()
    }

    private companion object {
        const val BUSY = "voice.busy"
        const val INVALID_REQUEST = "voice.invalid_request"
        const val MAX_CALL_IDS = 256
        const val MAX_REPLY = 16_384
        // One wall-clock budget for the entire delegation, including any queued corrections.
        const val TIMEOUT_MS = 60_000L
    }
}

/**
 * One delegated reply as it streams, capped at [max] characters. With [send], each new complete sentence goes out as soon as it
 * arrives; [send] answering false (the call was cancelled or interrupted) stops streaming, and the rest waits for [result].
 */
internal class StreamedReply(private val max: Int, private val send: (suspend (String) -> Boolean)?) {
    private val reply = StringBuilder()
    private var sent = 0
    private var streaming = send != null

    fun reset() { reply.setLength(sent) }

    suspend fun append(text: String) {
        reply.append(text, 0, minOf(text.length, max - reply.length))
        if (!streaming) return
        val end = AnswerSentences.lastEnd(reply, sent)
        if (end <= sent) return
        if (send?.invoke(reply.substring(sent, end)) == true) sent = end else streaming = false
    }

    /** The unsent rest and the whole reply. Never cuts a final surrogate pair (a sent chunk always ends in whitespace). */
    fun result(): DelegationResult.Text {
        if (reply.lastOrNull()?.isHighSurrogate() == true) reply.setLength(reply.length - 1)
        return DelegationResult.Text(reply.substring(sent), reply.toString())
    }
}

/** Where complete sentences end in a streamed reply: the answer chunks of contract section 7 (`tools.answer_progress`). */
internal object AnswerSentences {
    private const val TERMINATORS = ".!?\u2026\u3002"
    private const val CLOSERS = "\"')]\u201d\u2019"

    /**
     * The end (exclusive) of the last complete sentence in [text] after [from], whitespace after it included, or -1 when there is
     * none yet. A sentence is complete once a terminator (and any closing quote or bracket) is followed by whitespace, so the end
     * never falls inside a surrogate pair and a reply's unfinished last sentence waits for more text or for the result.
     */
    fun lastEnd(text: CharSequence, from: Int): Int {
        var end = -1
        var i = from
        while (i < text.length) {
            if (text[i] !in TERMINATORS) {
                i++
                continue
            }
            val closed = skip(text, i + 1) { it in CLOSERS }
            val after = skip(text, closed) { it.isWhitespace() }
            if (after > closed) end = after
            i = closed
        }
        return end
    }

    /** The first index at or after [from] whose character does not match [matches]. */
    private inline fun skip(text: CharSequence, from: Int, matches: (Char) -> Boolean): Int {
        var j = from
        while (j < text.length && matches(text[j])) j++
        return j
    }
}

/** Single-reader adapter control exchange over the legacy Realtime frames; the work is [Delegations]'. */
internal class LiveVoiceDelegation(
    scope: CoroutineScope,
    agent: AgentId,
    conversation: ConversationId,
    turns: VoiceTurns?,
    private val sendOutput: suspend (String) -> Unit,
    private val sendStatus: suspend (String) -> Unit,
) {
    private val delegations = Delegations(
        scope, agent, conversation, turns,
        { id, result -> sendOutput(output(id.value, result)); true },
        { id, phase -> sendStatus(status(id.value, phase)) },
    )

    /** True for adapter control events, which are never sent on to the device. */
    suspend fun consume(raw: String): Boolean {
        val event = parseObject(raw) ?: return false
        if (!event.isDelegation()) return false
        val id = event.string("call_id")?.takeIf(CALL_ID::matches) ?: return true
        delegations.request(ToolCallId(id), event.string("arguments")?.let(::parseObject)?.string("request"))
        return true
    }

    fun cancel() { delegations.cancel() }

    private fun status(id: String, phase: DelegationPhase): String = buildJsonObject {
        put("type", if (phase == DelegationPhase.CHECKING) "conversation.item.created" else "conversation.item.done")
        putJsonObject("item") {
            put("id", "delegation_$id")
            put("type", "function_call")
            put("name", DELEGATE_NAME)
            put("phase", phase.wire)
        }
    }.toString()

    private fun output(id: String, result: DelegationResult): String = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", id)
            put("output", payload(result).toString())
        }
    }.toString()

    private fun payload(result: DelegationResult): JsonObject = buildJsonObject {
        when (result) {
            is DelegationResult.Text -> put("text", result.text)
            is DelegationResult.Failed -> put("error", result.code)
        }
    }

    companion object {
        private const val DELEGATE_EVENT = "response.function_call_arguments.done"
        private const val DELEGATE_NAME = "delegate_to_chat"
        private val CALL_ID = Regex("[A-Za-z0-9_-]{1,64}")

        fun acceptsDeviceEvent(raw: String): Boolean {
            val event = parseObject(raw) ?: return true
            val type = event.string("type")
            if (type == "baken.live_context.v1" || event.isDelegation()) return false
            return type != "conversation.item.create" || (event["item"] as? JsonObject)?.string("type") != "function_call_output"
        }

        private fun JsonObject.isDelegation(): Boolean = string("type") == DELEGATE_EVENT && string("name") == DELEGATE_NAME

        private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun parseObject(raw: String): JsonObject? = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
    }
}
