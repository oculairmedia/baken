package com.letta.mobile.data.controller.node.iroh.voice.v2.decision

import com.letta.mobile.data.controller.node.iroh.voice.v2.live.DelegationPhase
import com.letta.mobile.data.controller.node.iroh.voice.v2.live.DelegationResult
import com.letta.mobile.data.controller.node.iroh.voice.v2.live.Delegations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.backend.port.ToolCallId
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.ToolErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What one relayed call delegates to: the agent and chat, the turns that run the work, and where its timeline rows go. */
internal class GateTarget(
    val agent: AgentId,
    val conversation: ConversationId,
    val turns: VoiceTurns?,
    val status: suspend (ToolCallId, DelegationPhase) -> Unit,
)

/**
 * The delegations of one live call, the model's and the host's own (contract section 7, host-originated delegation). Every
 * `user.*` and `reply.*` event goes through [observe]: it keeps the last few turns and the user item a model `tool.call` belongs to
 * (the latest `user.*` item). On a non-blank `user.transcript.final` it asks [judge] in the background, never in the path of the
 * voice's own reply; when the verdict delegates and the model has not called the tool for that line within [MODEL_GRACE_MS] of
 * the final, the host delegates the line itself through the same [Delegations] (same turn, timeout and caps), as a `host_` call
 * whose result goes to the plugin as `tool.result` with `in_reply_to`. One delegation per line: a model call for a line the host
 * is delegating is answered with the host's result instead, and a host delegation that fails sends nothing. Without a [judge]
 * every model call is delegated exactly as before.
 */
internal class LiveDelegationGate(
    private val scope: CoroutineScope,
    target: GateTarget,
    private val judge: LiveLineJudge?,
    private val send: suspend (BackendEvent) -> Unit,
) {
    private class Line(val item: String) {
        var model: ToolCallId? = null
        var host: ToolCallId? = null
        var hostResult: DelegationResult? = null
    }

    private val delegations = Delegations(scope, target.agent, target.conversation, target.turns, ::deliver, target.status)
    private val starts = Mutex()
    private val lines = LinkedHashMap<String, Line>()
    private val hostLines = HashMap<ToolCallId, Line>()
    private val turns = ArrayDeque<String>()
    private val judging = mutableListOf<Job>()
    private var speaking: String? = null
    private var lastUser: String? = null
    private var hostCalls = 0

    /** Records what a plugin event says about the conversation; a final line is judged in the background. */
    fun observe(event: BackendEvent) {
        when (event.type) {
            BackendEventType.USER_SPEECH_STARTED, BackendEventType.USER_SPEECH_ENDED, BackendEventType.USER_TRANSCRIPT_PARTIAL ->
                event.itemId?.let { item -> synchronized(lines) { lineOf(item) } }
            BackendEventType.USER_TRANSCRIPT_FINAL -> final(event)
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
        var joined = false
        var finished: DelegationResult? = null
        synchronized(lines) {
            val line = lastUser?.let(lines::get) ?: return@synchronized
            if (line.model != null) return@synchronized
            line.model = id
            if (line.host != null && line.hostResult !is DelegationResult.Failed) {
                joined = true
                finished = line.hostResult
            }
        }
        // Joined to the host's delegation of the same line: answered now if it already finished, else when it does.
        if (joined) finished?.let { send(answer(id, it)) } else delegations.request(id, request)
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
            val context = turns.takeLast(CONTEXT_TURNS).joinToString("\n").ifBlank { null }
            if (text.isNotEmpty()) remember("$USER$text")
            context to lineOf(item)
        }
        val judge = judge ?: return
        // Nothing to judge, or the model already delegated this line itself: no question is sent.
        if (text.isEmpty() || synchronized(lines) { line.model != null }) return
        val job = scope.launch { judgeAndMaybeDelegate(judge, line, text, context) }
        synchronized(lines) {
            judging.removeAll { it.isCompleted }
            judging += job
        }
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

    private suspend fun deliver(id: ToolCallId, result: DelegationResult) {
        val reply = synchronized(lines) {
            val line = hostLines[id]
                ?: return@synchronized answer(id, result).takeUnless { id.value.startsWith(HOST_PREFIX) }
            line.hostResult = result
            val model = line.model
            when {
                model != null -> answer(model, result)
                result is DelegationResult.Text -> BackendEvent(
                    type = BackendEventType.TOOL_RESULT, callId = id.value, text = result.text, inReplyTo = line.item,
                )
                else -> null
            }
        }
        reply?.let { send(it) }
    }

    private fun answer(id: ToolCallId, result: DelegationResult): BackendEvent = when (result) {
        is DelegationResult.Text -> BackendEvent(type = BackendEventType.TOOL_RESULT, callId = id.value, text = result.text)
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
            val oldest = lines.keys.first()
            lines.remove(oldest)?.host?.let(hostLines::remove)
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

        /** The `call_id` prefix the contract reserves for host-originated delegations. */
        const val HOST_PREFIX = "host_"

        /** How many preceding turns resolve a reference ("that", "same with Vancouver"). */
        const val CONTEXT_TURNS = 4
        private const val TURN_CHARS = 500
        private const val MAX_LINES = 32
        private const val USER = "User: "
        private const val ASSISTANT = "Assistant: "

        /** The delegated request: the line alone, or the preceding turns of the call and then the line. */
        fun request(line: String, context: String?): String =
            if (context == null) line else "Earlier in this voice call:\n$context\n\nThe user now says: $line"

        private fun toolError(code: String): ToolErrorCode =
            ToolErrorCode.entries.firstOrNull { "voice.${it.wire}" == code } ?: ToolErrorCode.DELEGATION_FAILED
    }
}
