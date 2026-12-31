package ca.oculair.baken.data.controller.node.iroh.voice.v2.decision

import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.REMINDER
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.REQUEST_LIMIT
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.DelegationPhase
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.DelegationResult
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.Delegations
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.backend.port.ToolCallId
import ca.oculair.baken.data.voice.backend.port.WriteCondition
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.backend.wire.ToolErrorCode
import ca.oculair.baken.data.voice.host.v2.live.ItemPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What one relayed call delegates to: the agent and chat, the turns that run the work, and where its timeline rows go. */
internal class GateTarget(
    val agent: AgentId,
    val conversation: ConversationId,
    val turns: VoiceTurns?,
    val status: suspend (ToolCallId, DelegationPhase) -> Unit,
)

/**
 * Which part of a delegated reply a model call's result carries: what was not already streamed to it as answer chunks (its own
 * delegation), or the whole reply (a call joined to a host delegation, which never saw the host's chunks under its own id).
 */
internal enum class ResultText { UNSENT, WHOLE_REPLY }

/**
 * The delegations of one live call, the model's and the host's own (contract section 7, host-originated delegation). Every
 * `user.*` and `reply.*` event goes through [observe]: it keeps the last few turns and the user item a model `tool.call` belongs to
 * (the latest `user.*` item). On a non-blank `user.transcript.final` it asks [judge] in the background, never in the path of the
 * voice's own reply; when the verdict delegates and the model has not called the tool for that line within [MODEL_GRACE_MS] of
 * the final, the host delegates the line itself through the same [Delegations] (same turn, timeout and caps), as a `host_` call
 * whose result goes to the plugin as `tool.result` with `in_reply_to`, after a `tool.progress` ([HOST_LOOKUP_STARTED]) sent the
 * moment its turn starts so the voice says it is looking and waits. One delegation per line: every model call id for a line the
 * host is delegating joins it and is answered once with the host's result (or error), never starting another turn; a repeated
 * joined id is answered no further. A host delegation that fails sends nothing of its own. Without a [judge] every model call
 * is delegated exactly as before.
 *
 * With [answerProgress] (the plugin's `tools.answer_progress`, contract section 7) the agent's reply streams: each complete
 * sentence goes to the plugin at once as a `tool.progress` `phase: "answer"` for the delegation's own call id (with the line's
 * `in_reply_to` for a `host_` one), and the terminal `tool.result` carries only the rest. A host delegation that visibly started
 * is always closed under its own id, with that rest or a `tool.error` and its `in_reply_to`, even when model ids joined it; each
 * joined model id is then answered after it, with the whole reply (one identity for every join of the line, early or late) or
 * the error. A `barge_in`, or the plugin's `tool.cancelled` for the call id, stops further chunks, including one still waiting
 * for the backend's write order (the rest still comes in the result); [cancel] stops the work. Without [answerProgress]
 * nothing streams and the frames are exactly the ones above.
 */
internal class LiveDelegationGate(
    private val scope: CoroutineScope,
    target: GateTarget,
    private val judge: LiveLineJudge?,
    private val send: suspend (BackendEvent) -> Unit,
    private val answerProgress: Boolean = false,
) {
    private class Line(val item: String) {
        var finalized = false
        var context: String? = null
        var model: ToolCallId? = null
        var host: ToolCallId? = null
        var hostResult: DelegationResult? = null

        /** The host's lookup-started progress went out: the voice knows this line is being looked up. */
        var started = false

        /** Model call ids joined to the host's delegation of this line, each answered once with its result. */
        val joined = mutableListOf<ToolCallId>()
    }

    /** What [modelCall] does with a model call id. */
    private sealed interface Join {
        data object Delegate : Join
        data object Answered : Join
        class Answer(val event: BackendEvent) : Join
    }

    private val rowStatus = target.status
    private val delegations = Delegations(
        scope, target.agent, target.conversation, target.turns, ::deliver, ::status, ::chunk.takeIf { answerProgress },
    )
    private val starts = Mutex()
    private val lines = LinkedHashMap<String, Line>()
    private val hostLines = HashMap<ToolCallId, Line>()
    private val joinedCalls = HashSet<ToolCallId>()
    private val turns = ArrayDeque<String>()
    private val judging = mutableListOf<Job>()

    /** Delegations under way (between their start and their result), and those that may stream no further chunk. */
    private val updates = HashMap<ToolCallId, Job>()
    private val stopped = HashSet<ToolCallId>()
    private val running = HashSet<ToolCallId>()
    private val quiet = HashSet<ToolCallId>()
    private var speaking: String? = null
    private var lastUser: String? = null
    private var hostCalls = 0

    /** Records what a plugin event says about the conversation; a final line is judged in the background. */
    fun observe(event: BackendEvent) {
        when (event.type) {
            BackendEventType.USER_SPEECH_STARTED, BackendEventType.USER_SPEECH_ENDED, BackendEventType.USER_TRANSCRIPT_PARTIAL ->
                event.itemId?.let { item -> synchronized(lines) { lineOf(item) } }
            BackendEventType.USER_TRANSCRIPT_FINAL -> final(event)
            BackendEventType.BARGE_IN -> synchronized(lines) { quiet += running }
            BackendEventType.TOOL_CANCELLED -> event.callId?.let { id -> synchronized(lines) { quiet += ToolCallId(id) } }
            BackendEventType.REPLY_STARTED -> synchronized(lines) { speaking = "" }
            BackendEventType.REPLY_TEXT -> synchronized(lines) { speaking = speaking?.plus(event.delta.orEmpty()) }
            BackendEventType.REPLY_DONE -> synchronized(lines) {
                val said = event.text?.takeIf { it.isNotBlank() } ?: speaking
                speaking = null
                said?.takeIf { it.isNotBlank() }?.let { remember("$ASSISTANT${it.trim()}") }
            }
            else -> Unit
        }
    }

    /** The model's own `tool.call` [id] with [request]: delegated, unless the host already delegates the line it belongs to. */
    suspend fun modelCall(id: ToolCallId, request: String?) = starts.withLock {
        when (val join = synchronized(lines) { join(id) }) {
            Join.Delegate -> delegations.request(id, request?.takeUnless { it.isBlank() }?.let {
                LiveDelegationGate.request(it, synchronized(lines) { lastUser?.let(lines::get)?.context })
            })
            Join.Answered -> Unit
            is Join.Answer -> send(join.event)
        }
    }

    /**
     * Joins model call [id] to the host's delegation of the latest user line when there is one; caller holds the lock. A joined
     * id is answered now if that delegation already finished, else when it does (in [deliver]), and once either way.
     */
    private fun join(id: ToolCallId): Join {
        val line = lastUser?.let(lines::get)
        if (line != null && line.model == null) line.model = id
        return when {
            id in joinedCalls -> Join.Answered
            line == null || line.host == null || line.hostResult is DelegationResult.Failed -> Join.Delegate
            joinedCalls.size >= MAX_JOINED_CALLS -> Join.Answer(answer(id, DelegationResult.Failed(BUSY)))
            else -> {
                joinedCalls += id
                // Still running: answered in deliver; already finished: answered now.
                line.hostResult?.let { Join.Answer(answer(id, it, ResultText.WHOLE_REPLY)) } ?: Join.Answered.also { line.joined += id }
            }
        }
    }

    /** Stops delegated work and pending judgements: the call is over. */
    fun cancel() {
        delegations.cancel()
        synchronized(lines) { judging.toList() }.forEach { it.cancel() }
    }

    private fun final(event: BackendEvent) {
        val item = event.itemId ?: return
        val text = event.text?.trim().orEmpty()
        val (context, line) = synchronized(lines) {
            if (lines[item]?.finalized == true) return
            val context = turns.takeLast(CONTEXT_TURNS).joinToString("\n").ifBlank { null }
            if (text.isNotEmpty()) remember("$USER$text")
            context to lineOf(item).also { it.context = context; it.finalized = text.isNotEmpty() }
        }
        val judge = judge ?: return
        // Nothing to judge, or the model already delegated this line itself: no question is sent.
        if (text.isEmpty()) return
        val active = delegations.active
        if (active != null) {
            synchronized(lines) {
                val previous = updates[active]
                judging.removeAll { it.isCompleted }
                updates[active] = scope.launch {
                    val outcome = judge.judge(text, context, running = true).outcome
                    if (outcome == LiveLineOutcome.PASS) {
                        val lookup = scope.launch { judgeAndMaybeDelegate(judge, line, text, context) }
                        synchronized(lines) { judging += lookup }
                    }
                    previous?.join()
                    update(active, outcome, text)
                }.also { judging += it }
            }
            return
        }
        if (synchronized(lines) { line.model != null }) return
        val job = scope.launch { judgeAndMaybeDelegate(judge, line, text, context) }
        synchronized(lines) {
            judging.removeAll { it.isCompleted }
            judging += job
        }
    }

    private suspend fun update(id: ToolCallId, outcome: LiveLineOutcome, text: String) {
        val cancel = outcome == LiveLineOutcome.CANCEL
        if (!cancel && outcome != LiveLineOutcome.UPDATE) return
        if (synchronized(lines) { id in stopped } || !delegations.update(id, text)) return
        if (cancel) {
            synchronized(lines) {
                stopped += id
                quiet += id
            }
            starts.withLock { delegations.stop(id) }
            closeCalls(id, DelegationResult.Text("I've passed on your request to stop."))
            return
        }
        val item = synchronized(lines) { hostLines[id]?.item }
        val notice = "Update passed on. Acknowledge it; do not say you are waiting."
        send(BackendEvent(type = BackendEventType.TOOL_PROGRESS, callId = id.value, text = notice, inReplyTo = item))
    }

    private suspend fun judgeAndMaybeDelegate(judge: LiveLineJudge, line: Line, text: String, context: String?) = coroutineScope {
        // The model gets MODEL_GRACE_MS from the final to call the tool itself; the judgement runs inside that window.
        val grace = launch { delay(MODEL_GRACE_MS) }
        val verdict = judge.judge(text, context)
        if (!verdict.delegates) {
            grace.cancel()
            return@coroutineScope
        }
        grace.join()
        startHost(line, request(text, context))
    }

    private suspend fun startHost(line: Line, request: String) = starts.withLock {
        val id = synchronized(lines) {
            if (line.model != null || line.host != null) return@withLock
            ToolCallId("$HOST_PREFIX${++hostCalls}").also {
                line.host = it
                hostLines[it] = line
            }
        }
        // A refusal (busy with another line, over the cap) comes back through deliver as Failed: nothing reaches the plugin.
        delegations.request(id, request)
    }

    /**
     * The host's delegation [id] is under way: the voice hears at once that the line is being looked up, before its result (sent
     * from [Delegations]' status on the turn it actually started, so a refused delegation tells the voice nothing).
     */
    private suspend fun status(id: ToolCallId, phase: DelegationPhase) {
        if (phase == DelegationPhase.CHECKING) {
            val item = synchronized(lines) {
                running += id
                hostLines[id]?.also { it.started = true }?.item
            }
            if (item != null) {
                send(BackendEvent(type = BackendEventType.TOOL_PROGRESS, callId = id.value, text = HOST_LOOKUP_STARTED, inReplyTo = item))
            }
        }
        rowStatus(id, phase)
    }

    /**
     * One answer chunk of delegation [id] (only with [answerProgress]): sent at once as a `phase: "answer"` progress, unless a
     * barge-in or the plugin's cancel quieted the delegation; false then, and the rest of the reply goes in its result.
     */
    private suspend fun chunk(id: ToolCallId, text: String): Boolean {
        val item = synchronized(lines) {
            if (id in quiet) return false
            hostLines[id]?.item
        }
        if (id.value.startsWith(HOST_PREFIX) && item == null) return false
        // Checked again when the chunk's turn in the backend's write order comes: a barge-in or cancel that arrives while the
        // chunk waits drops it there, and it stays in the result.
        val stillLoud = WriteCondition { synchronized(lines) { id !in quiet } }
        withContext(stillLoud) {
            send(
                BackendEvent(
                    type = BackendEventType.TOOL_PROGRESS, callId = id.value, text = text, phase = ItemPhase.ANSWER, inReplyTo = item,
                ),
            )
        }
        return !stillLoud.refused
    }

    private suspend fun deliver(id: ToolCallId, result: DelegationResult) {
        val pending = synchronized(lines) { updates.remove(id) }
        if (result is DelegationResult.Failed && result.code == "voice.delegation_timeout") pending?.cancel()
        pending?.join()
        synchronized(lines) {
            running -= id
            quiet -= id
            if (stopped.remove(id)) return
        }
        closeCalls(id, result)
    }

    private suspend fun closeCalls(id: ToolCallId, result: DelegationResult) {
        val replies = synchronized(lines) {
            val line = hostLines.remove(id)
                ?: return@synchronized listOfNotNull(answer(id, result).takeUnless { id.value.startsWith(HOST_PREFIX) })
            line.hostResult = result
            val joined = line.joined.toList().also { line.joined.clear() }
            listOfNotNull(hostClose(id, line, result, joined.isNotEmpty())) + joined.map { answer(it, result, ResultText.WHOLE_REPLY) }
        }
        replies.forEach { send(it) }
    }

    /**
     * The host's own close of its delegation [id] of [line], if it gets one: its result when no model call joined it; with
     * [answerProgress], always once it visibly started (the voice was told it is looking, and may have had chunks), with only the
     * unsent rest or the error, before any joined call is answered. Otherwise (a failure, or joined without answer chunks) none.
     */
    private fun hostClose(id: ToolCallId, line: Line, result: DelegationResult, joined: Boolean): BackendEvent? = when {
        answerProgress && line.started || !joined && result is DelegationResult.Text -> when (result) {
            is DelegationResult.Text ->
                BackendEvent(type = BackendEventType.TOOL_RESULT, callId = id.value, text = result.text, inReplyTo = line.item)
            is DelegationResult.Failed ->
                BackendEvent(type = BackendEventType.TOOL_ERROR, callId = id.value, code = toolError(result.code), inReplyTo = line.item)
        }
        else -> null
    }

    /** The answer to model call [id], carrying the part of the reply [text] picks. */
    private fun answer(id: ToolCallId, result: DelegationResult, text: ResultText = ResultText.UNSENT): BackendEvent = when (result) {
        is DelegationResult.Text ->
            BackendEvent(
                type = BackendEventType.TOOL_RESULT,
                callId = id.value,
                text = if (text == ResultText.WHOLE_REPLY) result.full else result.text,
            )
        is DelegationResult.Failed -> BackendEvent(type = BackendEventType.TOOL_ERROR, callId = id.value, code = toolError(result.code))
    }

    private fun remember(turn: String) {
        turns.addLast(turn.take(TURN_CHARS))
        while (turns.size > CONTEXT_TURNS + 1) turns.removeFirst()
    }

    /** The line of user [item], now the latest; caller holds the lock. Old lines are forgotten past [MAX_LINES]. */
    private fun lineOf(item: String): Line {
        lastUser = item
        val line = lines.getOrPut(item) { Line(item) }
        while (lines.size > MAX_LINES) {
            lines.remove(lines.keys.first())
        }
        return line
    }

    internal companion object {
        /**
         * How long after a line's final the model has to call the delegation tool itself before the host does. AmphionLive
         * usually speaks a short holding line first and calls the tool right after it; two seconds covers that holding line
         * while the judgement (at most [LiveLineJudge.JUDGE_TIMEOUT_MS]) runs inside the same window, so the host adds at most
         * half a second to a line the model never delegates.
         */
        const val MODEL_GRACE_MS = 2_000L

        /**
         * What the voice is told the moment the host starts delegating a line itself (a `tool.progress` before the result), so it
         * says it is looking and waits for the answer instead of improvising. In the voice's own words: the voice is the agent, so
         * the text names no other party, and it says only what is happening.
         */
        const val HOST_LOOKUP_STARTED = "Looking that up now; the answer will come in a moment."

        /** The `call_id` prefix the contract reserves for host-originated delegations. */
        const val HOST_PREFIX = "host_"

        /** How many preceding turns resolve a reference ("that", "same with Vancouver"). */
        const val CONTEXT_TURNS = 4
        private const val TURN_CHARS = 500
        private const val MAX_LINES = 32
        private const val MAX_JOINED_CALLS = 256
        private const val BUSY = "voice.busy"
        private const val USER = "User: "
        private const val ASSISTANT = "Assistant: "

        /** The delegated request: the newest words first, followed by any earlier turns. */
        fun request(line: String, context: String?): String {
            val header = "\n\nEarlier in this voice call:\n"
            val room = REQUEST_LIMIT - line.length - REMINDER.length - header.length
            if (context == null || room <= 0) return line
            return line + header + context.takeLast(room).dropWhile { it.isLowSurrogate() }
        }

        private fun toolError(code: String): ToolErrorCode =
            ToolErrorCode.entries.firstOrNull { "voice.${it.wire}" == code } ?: ToolErrorCode.DELEGATION_FAILED
    }
}
