package com.letta.mobile.data.controller.node.iroh.voice.v2.host

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Invalid
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Refuse
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.DecisionInput
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.TriageRoute
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.DeviceStand
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.VoiceSettingsStore
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.host.v2.PairedPeerId
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import com.letta.mobile.data.voice.host.v2.turn.ReplyRole
import com.letta.mobile.data.voice.host.v2.turn.TurnInputKind
import com.letta.mobile.data.voice.host.v2.turn.TurnOutcome
import com.letta.mobile.data.voice.host.v2.turn.TurnRoute
import com.letta.mobile.data.voice.host.v2.turn.TurnStartRequest
import com.letta.mobile.data.voice.host.v2.turn.TurnSummary
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How the host decides a turn's route; null when it cannot (no decision model, or it failed): the turn is then answered. */
internal fun interface TurnTriage {
    /** The route for [input], or null to answer through the agent. */
    suspend fun route(input: DecisionInput): TriageRoute?
}

/** How the host speaks a sentence of a reply: PCM chunks as they are made. A failure leaves that sentence silent. */
internal fun interface TurnSpeech {
    /** [text] spoken. */
    fun speak(text: String): Flow<PcmChunk>
}

/**
 * Serves `voice.v2.turn.start`: resolves who the turn is for (the phrase's agent, the named agent, else the primary agent),
 * binds it to a conversation ([conversations]), triages the words ([triage]), sends them to the agent as that conversation's
 * next user message ([turns], correlated to the turn's own run), and streams the agent's reply back sentence by sentence as
 * `reply_text` with its speech ([speech]) as `speech_format` / `speech_audio`.
 *
 * Alpha decisions, all visible on the wire as the contract allows:
 * - Starting a turn is an explicit act, so it makes the asking device the active one (a takeover, as the alpha client's
 *   `device.select` would); a device displaced while its turn runs has that turn cancelled.
 * - Every route but `ignore` is answered through the agent (`decision` `answer`): live calls are not served yet, so an
 *   escalation is answered, and the lookup fast path is not wired, so a lookup is the agent's too.
 * - Only text input is served (`input.kind` `text`, or audio carrying a local `text`); audio alone is `voice.unsupported`.
 * - One turn runs at a time on this host (`voice.busy` otherwise). A repeated `turn_id` attaches: `accepted.duplicate`
 *   then the first turn's summary, without its speech.
 * - Cancelling (stream cancel or `voice.v2.turn.cancel`) stops listening and speaking; the agent's run itself finishes in
 *   the conversation (no `abort_message`, which could stop a run someone else started there).
 */
internal class VoiceTurnService(
    private val settings: VoiceSettingsStore,
    private val devices: ActiveVoiceDevices,
    private val conversations: VoiceConversations,
    private val turns: VoiceTurns,
    private val triage: TurnTriage,
    private val speech: TurnSpeech,
    private val firstReplyTimeoutMs: Long = FIRST_REPLY_TIMEOUT_MS,
) {
    private val running = ConcurrentHashMap<VoiceTurnId, Running>()
    private val done = object : LinkedHashMap<VoiceTurnId, TurnSummary>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<VoiceTurnId, TurnSummary>?): Boolean = size > MAX_DONE
    }
    private val busy = java.util.concurrent.atomic.AtomicReference<VoiceTurnId?>(null)

    init {
        devices.onStopped { peer, _ -> running.values.filter { it.peer == peer }.forEach { it.job.cancel() } }
    }

    private class Running(val peer: PairedPeerId, val job: Job, val summary: CompletableDeferred<TurnSummary>)

    /** Cancels [turn] of [peer]; `voice.v2.unknown_turn` when that peer has no such turn running or recently done. */
    fun cancel(peer: PairedPeerId, turn: VoiceTurnId) {
        val active = running[turn]
        if (active != null && active.peer == peer) {
            active.job.cancel()
            return
        }
        if (synchronized(done) { done.containsKey(turn) }) return
        voiceV2Refuse(VoiceV2Failure.UNKNOWN_TURN)
    }

    /** Runs [request] for [peer], writing each stream frame through [emit]; returns the final summary. */
    suspend fun run(peer: PairedPeerId, request: TurnStartRequest, emit: suspend (JsonObject) -> Unit): JsonElement {
        synchronized(done) { done[request.turnId] }?.let { return duplicate(it, emit) }
        running[request.turnId]?.let { first ->
            if (first.peer != peer) voiceV2Refuse(VoiceV2Failure.UNKNOWN_TURN)
            return duplicate(first.summary.await(), emit)
        }
        val text = wordsOf(request)
        ensureActive(peer)
        val agent = resolveAgent(request)
        val focused = request.target.focus?.takeIf { it.agentId == agent }?.conversationId
        if (!busy.compareAndSet(null, request.turnId)) voiceV2Refuse(VoiceV2Failure.BUSY)
        val summary = CompletableDeferred<TurnSummary>()
        running[request.turnId] = Running(peer, currentCoroutineContext().job, summary)
        try {
            val conversation = conversations.conversationFor(agent, focused)
            val result = TurnRun(request.turnId, agent, conversation, emit).run(text)
            summary.complete(result)
            synchronized(done) { done[request.turnId] = result }
            return VoiceV2Routes.wire(TurnSummary.serializer(), result)
        } catch (failure: Throwable) {
            summary.completeExceptionally(failure)
            throw failure
        } finally {
            running.remove(request.turnId)
            busy.compareAndSet(request.turnId, null)
        }
    }

    private suspend fun duplicate(first: TurnSummary, emit: suspend (JsonObject) -> Unit): JsonElement {
        emit(accepted(first.turnId, first.agentId, first.conversationId, duplicate = true))
        return VoiceV2Routes.wire(TurnSummary.serializer(), first)
    }

    /** The words of the turn: its text, or the local text an audio turn carries; audio alone is not served yet. */
    private fun wordsOf(request: TurnStartRequest): String {
        val text = request.input.text?.trim()
        return when (request.input.kind) {
            TurnInputKind.TEXT -> text?.takeIf { it.isNotEmpty() } ?: voiceV2Invalid()
            TurnInputKind.AUDIO -> text?.takeIf { it.isNotEmpty() } ?: voiceV2Refuse(VoiceV2Failure.UNSUPPORTED)
            TurnInputKind.UNKNOWN -> voiceV2Invalid()
        }
    }

    /** Starting a turn is an explicit act: the asking device becomes the active one. */
    private fun ensureActive(peer: PairedPeerId) {
        if (devices.stand(peer) !is DeviceStand.Active) devices.select(peer)
    }

    private suspend fun resolveAgent(request: TurnStartRequest): AgentId {
        val target = request.target
        target.agentId?.let { return it }
        val stored = settings.status()
        target.wakeModelId?.let { model ->
            return stored.wakeAssignments.firstOrNull { it.modelId == model }?.agentId
                ?: stored.primaryAgentId
                ?: voiceV2Refuse(VoiceV2Failure.UNKNOWN_PHRASE)
        }
        return stored.primaryAgentId ?: voiceV2Refuse(VoiceV2Failure.NO_TARGET)
    }

    /** One turn's stream: the frames in contract order, the sentence segments and the speech position. */
    private inner class TurnRun(
        private val id: VoiceTurnId,
        private val agent: AgentId,
        private val conversation: ConversationId,
        private val emit: suspend (JsonObject) -> Unit,
    ) {
        private var segment = 0
        private var formatSent = false
        private var samples = 0L

        suspend fun run(text: String): TurnSummary {
            emit(accepted(id, agent, conversation, duplicate = false))
            val route = routeOf(text)
            emit(buildJsonObject {
                put("event", "decision")
                put("turn_id", id.value)
                put("route", route.wire)
                put("seed_audio_requested", false)
            })
            if (route == TurnRoute.IGNORE) return summary(TurnOutcome.IGNORED)
            return summary(answer(text))
        }

        private suspend fun routeOf(text: String): TurnRoute {
            val decided = try {
                triage.route(DecisionInput(text))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                VoiceV2Telemetry.event("triage.failed", "class" to expectedFailure::class.simpleName)
                null
            }
            VoiceV2Telemetry.event("triage.decided", "route" to (decided?.name ?: "none"))
            return if (decided == TriageRoute.IGNORE) TurnRoute.IGNORE else TurnRoute.ANSWER
        }

        /** Sends [text] to the agent and speaks its reply as it streams; how the turn ended. */
        private suspend fun answer(text: String): TurnOutcome = coroutineScope {
            // overflow: one entry per sentence of one agent reply, drained by this coroutine as it speaks.
            val sentences = Channel<String>(Channel.UNLIMITED)
            val first = CompletableDeferred<Boolean>()
            val producer = launch {
                val splitter = SentenceSplitter()
                var failed = false
                try {
                    turns.submit(agent, conversation, id, text).collect { reply ->
                        when (reply) {
                            is VoiceReply.Text -> {
                                first.complete(true)
                                splitter.add(reply.text).forEach { sentences.send(it) }
                            }
                            is VoiceReply.Finished -> failed = reply.failed
                        }
                    }
                    splitter.rest()?.let { sentences.send(it) }
                } finally {
                    first.complete(!failed)
                    sentences.close()
                }
            }
            val answered = withTimeoutOrNull(firstReplyTimeoutMs) { first.await() }
            if (answered == null) {
                producer.cancel()
                VoiceV2Telemetry.event("turn.agent_unavailable")
                return@coroutineScope TurnOutcome.AGENT_UNAVAILABLE
            }
            for (sentence in sentences) say(sentence)
            if (segment == 0) TurnOutcome.AGENT_UNAVAILABLE else TurnOutcome.ANSWERED
        }

        /** One sentence: its text frame, then its speech; a speech failure leaves a gap for that sentence only. */
        private suspend fun say(sentence: String) {
            val ordinal = segment++
            emit(buildJsonObject {
                put("event", "reply_text")
                put("role", ReplyRole.ANSWER.wire)
                put("segment", ordinal)
                put("text", sentence)
            })
            val from = samples
            try {
                speech.speak(spoken(sentence)).collect { chunk -> audio(ordinal, chunk) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                val code = (expectedFailure as? VoiceV2Refusal)?.code?.wire ?: expectedFailure::class.simpleName
                VoiceV2Telemetry.event("speech.failed", "outcome" to code)
                emit(buildJsonObject {
                    put("event", "speech_gap")
                    put("segment", ordinal)
                    put("from_position", from)
                    put("to_position", samples)
                })
            }
        }

        private suspend fun audio(ordinal: Int, chunk: PcmChunk) {
            if (!formatSent) {
                emit(buildJsonObject {
                    put("event", "speech_format")
                    put("sample_rate_hz", chunk.format.sampleRateHz)
                    put("channels", chunk.format.channels)
                    put("sample_format", S16LE)
                })
                formatSent = true
            }
            val frameSamples = chunk.format.channels
            val perFrame = HostVoiceV2Wire.MAX_LIVE_AUDIO_BYTES / (frameSamples * BYTES_PER_SAMPLE) * frameSamples
            var offset = 0
            while (offset < chunk.samples.size) {
                val end = minOf(offset + perFrame, chunk.samples.size)
                emit(buildJsonObject {
                    put("event", "speech_audio")
                    put("segment", ordinal)
                    put("sample_position", samples)
                    put("pcm", Base64.encode(littleEndian(chunk.samples, offset, end)))
                })
                samples += (end - offset) / frameSamples
                offset = end
            }
        }

        private fun summary(outcome: TurnOutcome) = TurnSummary(id, conversation, agent, outcome, samples)
    }

    internal companion object {
        /** How long the agent may take before its first words; then the turn is `agent_unavailable`. */
        const val FIRST_REPLY_TIMEOUT_MS = 90_000L
        private const val MAX_DONE = 64
        private const val S16LE = "s16le"
        private const val BYTES_PER_SAMPLE = 2
        private const val BYTE_MASK = 0xFF
        private const val BITS_PER_BYTE = 8

        fun accepted(id: VoiceTurnId, agent: AgentId, conversation: ConversationId, duplicate: Boolean): JsonObject = buildJsonObject {
            put("event", "accepted")
            put("turn_id", id.value)
            put("agent_id", agent.value)
            put("conversation_id", conversation.value)
            put("duplicate", duplicate)
        }

        /** Markdown and symbols that read badly aloud are dropped; the reply text frame keeps the original. */
        fun spoken(sentence: String): String = sentence.replace(Regex("[*_`#>|~]+"), "").replace(Regex("\\s+"), " ").trim()

        private fun littleEndian(samples: ShortArray, from: Int, to: Int): ByteArray {
            val bytes = ByteArray((to - from) * BYTES_PER_SAMPLE)
            for (index in from until to) {
                val at = (index - from) * BYTES_PER_SAMPLE
                bytes[at] = (samples[index].toInt() and BYTE_MASK).toByte()
                bytes[at + 1] = (samples[index].toInt() shr BITS_PER_BYTE).toByte()
            }
            return bytes
        }
    }
}

/**
 * Cuts streamed reply text into whole sentences: a sentence ends at `.`, `!`, `?` or `…` followed by white space, or at a
 * line break, and is at least a few characters long (so "e.g." or a list marker does not split it). [rest] is what is
 * left when the reply ends.
 */
internal class SentenceSplitter {
    private val buffer = StringBuilder()

    /** Adds [piece] and returns the sentences it completed. */
    fun add(piece: String): List<String> {
        buffer.append(piece)
        val out = ArrayList<String>()
        var start = 0
        var index = 0
        while (index < buffer.length) {
            val char = buffer[index]
            val next = buffer.getOrNull(index + 1)
            val ends = char == '\n' || (char in ENDINGS && next != null && next.isWhitespace())
            if (ends && index + 1 - start >= MIN_SENTENCE) {
                buffer.substring(start, index + 1).trim().takeIf { it.isNotEmpty() }?.let(out::add)
                start = index + 1
            }
            index++
        }
        buffer.delete(0, start)
        return out
    }

    /** What is left once the reply ended; null when nothing is. */
    fun rest(): String? = buffer.toString().trim().takeIf { it.isNotEmpty() }.also { buffer.clear() }

    private companion object {
        val ENDINGS = setOf('.', '!', '?', '…')
        const val MIN_SENTENCE = 8
    }
}
