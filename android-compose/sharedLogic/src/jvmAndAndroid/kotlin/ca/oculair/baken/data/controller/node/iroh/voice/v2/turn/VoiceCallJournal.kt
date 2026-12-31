package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.live.ResponseStatus
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Who spoke one line of a live call: the person, or the agent itself through its voice. */
internal enum class VoiceSpeaker(val label: String) {
    USER("user"),
    VOICE("you (voice)"),
}

/**
 * One line of a live call: who spoke, when (milliseconds after the call began) and the words, on one line. [interrupted] marks a
 * reply that was cut off: its words are what was said before the cut. The person's conversation: never log the text.
 */
internal data class VoiceCallLine(val speaker: VoiceSpeaker, val atMs: Long, val text: String, val interrupted: Boolean = false) {
    override fun toString(): String = "VoiceCallLine(speaker=$speaker, atMs=$atMs, chars=${text.length}, interrupted=$interrupted)"
}

/**
 * What one live call said, in order, as it is journaled into the agent's conversation: one `user` message whose text is a
 * `<voice_call>` block, under the client message id [messageId] (one per call, so a retried write is the same message). The
 * block tells the agent the call was its own voice and that nothing is waiting for an answer; [linesIn] reads it back, so the
 * next call's handoff quotes the call's turns as turns.
 */
internal data class VoiceCallRecord(val call: VoiceCallId, val startedAtMs: Long, val endedAtMs: Long, val lines: List<VoiceCallLine>) {
    /** The client message id of the call's journal entry. */
    val messageId: String get() = "$MESSAGE_PREFIX${call.value}"

    /** The journal entry's text: the header, the agent's instruction and the call's lines that fit, newest kept. */
    fun render(): String {
        val rendered = lines.map(::renderLine)
        val kept = ArrayDeque<String>()
        var chars = 0
        for (line in rendered.asReversed()) {
            if (chars + line.length + 1 > MAX_TRANSCRIPT_CHARS) break
            kept.addFirst(line)
            chars += line.length + 1
        }
        val omitted = if (kept.size < rendered.size) listOf(OMITTED) else emptyList()
        val header = "<$TAG call=\"${call.value}\" started=\"${iso(startedAtMs)}\" ended=\"${iso(endedAtMs)}\">"
        return (listOf(header, INSTRUCTION) + omitted + kept + "</$TAG>").joinToString("\n")
    }

    override fun toString(): String = "VoiceCallRecord(call=${call.value}, lines=${lines.size})"

    companion object {
        const val TAG = "voice_call"
        const val MESSAGE_PREFIX = "voice-call-"
        const val MAX_LINE_CHARS = 2_000
        const val MAX_TRANSCRIPT_CHARS = 24_000

        /** What the agent is told about the block: whose words these are, and that nobody is waiting for an answer. */
        const val INSTRUCTION = "This is the transcript of a live voice call you just had with the user: \"you (voice)\" is you, " +
            "speaking through your voice. Remember it as part of this conversation. The call is over and the user is not " +
            "waiting for an answer, so do not reply to it or act on it; acknowledge it with only: Noted."
        private const val OMITTED = "[the start of the call is omitted]"
        private const val CUT = " [cut off]"
        private const val WORDS = 4

        /** A whole entry: the header [render] writes (call, start and end), the body, the closing tag; nothing else. */
        private val block = Regex(
            "^\\s*<$TAG call=\"[^\"<>\\n]+\" started=\"[^\"<>\\n]+\" ended=\"[^\"<>\\n]+\">\\n([\\s\\S]*?)\\n</$TAG>\\s*$",
        )
        private val line = Regex("^\\[(\\d{1,4}):(\\d{2})] (user|you \\(voice\\)): (.*)$")

        /**
         * The lines of a journal entry [text], oldest first; null when [text] is not one: no entry header, or not one line of a
         * call in it (a person who typed the tag wrote their own words, which stay theirs).
         */
        fun linesIn(text: String): List<VoiceCallLine>? {
            val body = block.find(text)?.groupValues?.get(1) ?: return null
            return body.lines().mapNotNull(::lineOf).takeIf { it.isNotEmpty() }
        }

        private fun lineOf(raw: String): VoiceCallLine? {
            val match = line.find(raw) ?: return null
            val (minutes, seconds, who) = match.destructured
            val words = match.groupValues[WORDS]
            val speaker = VoiceSpeaker.entries.first { it.label == who }
            val cut = words.endsWith(CUT)
            val atMs = (minutes.toLong() * 60 + seconds.toLong()) * 1_000
            return VoiceCallLine(speaker, atMs, words.removeSuffix(CUT), cut)
        }

        private fun renderLine(line: VoiceCallLine): String {
            val seconds = line.atMs.coerceAtLeast(0) / 1_000
            // ASCII digits whatever the host's locale: [line] reads `\d`, which is ASCII only.
            val stamp = "[${twoDigits(seconds / 60)}:${twoDigits(seconds % 60)}]"
            return "$stamp ${line.speaker.label}: ${line.text}${if (line.interrupted) CUT else ""}"
        }

        private fun twoDigits(value: Long): String = value.toString().padStart(2, '0')

        private fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()
    }
}

/**
 * A journaled call as the next call may be told of it: where it fell in the chat ([after] that many turns) and what the person
 * [raised] on it. Never quoted as turns: only summarised as history. [told] is the last of what the voice said, for a voice
 * backend that can be told its own earlier words without copying them; empty for any other.
 */
internal data class VoiceCallNote(val after: Int, val raised: List<String>, val told: List<String> = emptyList())

/**
 * What a live call said, collected from the plugin's events as the device was shown them: each final user transcript, and each
 * reply the voice spoke (its whole text when it completed, what was heard when it was cut, and what had streamed when the call
 * dropped mid-reply). Tool calls are not lines: a delegated request is already its own turn in the conversation. Not
 * thread-safe: the relay's one reader calls [observe] in event order.
 *
 * Lines are in the order the words were SPOKEN, not the order their events arrived: a user's final transcript lands after the
 * speech ended (often after the reply it prompted has started), so each line carries the plugin's own stage clock (`t_ms`, 0
 * at `session.open`) for when it began: a user line's `user.speech_started`, a reply's `reply.started`. When the stream has no
 * such start for a user item, the best available stands in, in this order: its first transcript partial, its
 * `user.speech_ended`, its final transcript's own stamp, and, for an event with no `t_ms` at all, the moment it reached the
 * device. A reply's start is its `reply.started` (or, if that never came, its first event). Lines are sorted by that time,
 * ties keeping arrival order.
 */
internal class VoiceCallJournal(
    private val call: VoiceCallId,
    private val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
) {
    /** One turn of the call; [atMs] is when it began (see the class comment), and the turns are listed by it. */
    private class Turn(val speaker: VoiceSpeaker, val atMs: Long) {
        val streamed = StringBuilder()
        var text: String? = null
        var interrupted = false
        var done = false
    }

    private val started = now()
    private val turns = mutableListOf<Turn>()
    private val replies = HashMap<String, Turn>()
    private val users = HashSet<String>()

    /** When each user item began, by item: its speech start, else the first thing the stream said of it. */
    private val userStarts = HashMap<String, Long>()
    private val userStartsConfirmed = HashSet<String>() // items whose start is a `user.speech_started`, not a stand-in
    private val userEnds = HashMap<String, Long>()

    /** Takes one event the device was shown. */
    fun observe(event: BackendEvent) {
        when (event.type) {
            BackendEventType.USER_SPEECH_STARTED, BackendEventType.USER_SPEECH_ENDED, BackendEventType.USER_TRANSCRIPT_PARTIAL ->
                userMoment(event)
            BackendEventType.USER_TRANSCRIPT_FINAL -> userFinal(event)
            BackendEventType.REPLY_STARTED -> event.itemId?.let { reply(it, event) }
            BackendEventType.REPLY_TEXT -> event.itemId?.let { reply(it, event) }?.let { event.delta?.let(it.streamed::append) }
            BackendEventType.REPLY_DONE -> event.itemId?.let { reply(it, event) }?.let { replyDone(it, event) }
            BackendEventType.ITEM_TRUNCATED -> replies[event.itemId]?.let { reply ->
                reply.interrupted = true
                event.text?.let { reply.text = it }
            }
            else -> Unit
        }
    }

    /** Notes when a user item began: its speech start wins over its first partial, which stands in only until a start arrives. */
    private fun userMoment(event: BackendEvent) {
        val item = event.itemId ?: return
        when (event.type) {
            BackendEventType.USER_SPEECH_STARTED -> if (userStartsConfirmed.add(item)) userStarts[item] = stamp(event)
            BackendEventType.USER_SPEECH_ENDED -> userEnds.putIfAbsent(item, stamp(event))
            else -> userStarts.putIfAbsent(item, stamp(event))
        }
    }

    /** The call so far; a reply still streaming counts as cut off. */
    fun record(): VoiceCallRecord = VoiceCallRecord(call, started, now(), turns.sortedBy { it.atMs }.mapNotNull(::lineOf))

    private fun userFinal(event: BackendEvent) {
        val item = event.itemId ?: return
        val words = event.text?.takeIf { it.isNotBlank() } ?: return
        if (!users.add(item)) return
        // A speech start (or first partial) is when the words began; otherwise the end of the speech, and only then the final itself.
        val began = userStarts[item] ?: userEnds[item] ?: stamp(event)
        turns += Turn(VoiceSpeaker.USER, began).apply {
            text = words
            done = true
        }
    }

    private fun reply(item: String, event: BackendEvent): Turn =
        replies.getOrPut(item) { Turn(VoiceSpeaker.VOICE, stamp(event)).also { turns += it } }

    private fun replyDone(reply: Turn, event: BackendEvent) {
        reply.done = true
        if (event.status != ResponseStatus.COMPLETED) reply.interrupted = true
        if (reply.text == null) event.text?.let { reply.text = it }
    }

    private fun lineOf(turn: Turn): VoiceCallLine? {
        val words = oneLine(turn.text ?: turn.streamed.toString()).takeIf { it.isNotEmpty() } ?: return null
        return VoiceCallLine(turn.speaker, turn.atMs, words, interrupted = turn.interrupted || !turn.done)
    }

    /** When [event] happened on the call's clock: the plugin's own stamp, else the moment it reached the device. */
    private fun stamp(event: BackendEvent): Long = event.tMs?.coerceAtLeast(0) ?: elapsed()

    private fun elapsed(): Long = (now() - started).coerceAtLeast(0)

    private fun oneLine(text: String): String {
        val flat = whitespace.replace(text, " ").trim()
        val max = VoiceCallRecord.MAX_LINE_CHARS
        if (flat.length <= max) return flat
        // Never cut a surrogate pair in half.
        return flat.substring(0, if (flat[max - 1].isHighSurrogate()) max - 1 else max)
    }

    private companion object {
        val whitespace = Regex("\\s+")
    }
}

/** Files a call's record in an agent's conversation; true when the App Server took it. */
internal fun interface VoiceCallJournalWriter {
    suspend fun write(agent: AgentId, conversation: ConversationId, record: VoiceCallRecord): Boolean
}

/**
 * [VoiceCallJournalWriter] over the App Server, the canonical path every client's input takes, so the entry is the
 * conversation's own (journaled, ordered, fanned out to every viewer) and lives in no store of the host's.
 *
 * letta-code 0.34.70 has no way to add a message to a conversation without a turn: `input` takes `create_message`,
 * `approval_response` and `teleport_continue` only, and a `create_message` with content is always queued and pumped into a
 * turn; `conversation_update` changes metadata only; no other command writes messages. Writing `messages.jsonl` behind the App
 * Server is not an option either: its store keeps the transcript resident and chains each entry to the last one it wrote. So
 * the call is filed as ONE turn: a single `user` message carrying the whole call as a `<voice_call>` block that tells the agent
 * to file it and not answer. It costs one model call and shows as a turn. Interactive tools are left out, as for any headless
 * input; the turn is not listened to.
 */
internal class AppServerVoiceCallJournal(
    private val client: AppServerClient,
    private val requestId: () -> String = { "voice-${UUID.randomUUID()}" },
) : VoiceCallJournalWriter {
    override suspend fun write(agent: AgentId, conversation: ConversationId, record: VoiceCallRecord): Boolean {
        val command = AppServerCommand.Input(
            requestId = requestId(),
            runtime = AppServerRuntimeScope(agentId = agent.value, conversationId = conversation.value),
            payload = AppServerInputPayload.CreateMessage(
                messages = listOf(AppServerInputMessage.userText(record.render(), clientMessageId = record.messageId)),
                excludeInteractiveTools = true,
            ),
        )
        return client.inputAwaitingAcceptance(command).accepted
    }
}

/**
 * Files an ended call's [record] in [conversation] once, in [scope]: nothing when the call said nothing, when there is no
 * [writer], or when [mayFile] (asked now) says the peer may not read that conversation. Never throws; the outcome is logged
 * without the words.
 */
internal fun fileVoiceCall(
    scope: CoroutineScope,
    writer: VoiceCallJournalWriter?,
    agent: AgentId,
    conversation: ConversationId,
    record: VoiceCallRecord,
    mayFile: () -> Boolean,
): Job? {
    if (writer == null || record.lines.isEmpty()) return null
    if (!mayFile()) {
        journalEvent(record, "not_permitted")
        return null
    }
    return scope.launch {
        val state = try {
            when (withTimeoutOrNull(JOURNAL_TIMEOUT_MS) { writer.write(agent, conversation, record) }) {
                true -> "filed"
                false -> "rejected"
                null -> "timeout"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            "unreachable"
        }
        journalEvent(record, state)
    }
}

private fun journalEvent(record: VoiceCallRecord, state: String) = Telemetry.event(
    "VoiceLive", "live.journal", "callId" attr record.call.value, "lines" attr record.lines.size, "state" attr state,
    level = if (state == "filed" || state == "not_permitted") Telemetry.Level.INFO else Telemetry.Level.WARN,
)

private const val JOURNAL_TIMEOUT_MS = 10_000L
