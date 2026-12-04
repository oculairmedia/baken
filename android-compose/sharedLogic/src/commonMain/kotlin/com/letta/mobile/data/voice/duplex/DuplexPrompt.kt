package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.responder.VoiceChatRow
import com.letta.mobile.data.voice.responder.VoiceRowKind

/**
 * Builds the `text_prompt` a duplex call starts with: the Alba persona, one line saying she is the
 * voice of the agent continuing this chat, and an excerpt of the conversation so far.
 *
 * The server pins the whole prompt (with the voice sample) into a fixed budget and refuses the call
 * when it does not fit, so the WHOLE prompt is capped at [maxChars]. The excerpt gets what the persona
 * and the agent line leave: the newest user and assistant messages (no tool, reasoning or error
 * rows), newest last, trimmed from the oldest end on a message boundary; a single newest message
 * longer than the room left is cut from its start, keeping its end.
 */
object DuplexPrompt {
    /** The persona the reference client sends by default. */
    const val PERSONA: String = "You are Alba, a warm, easygoing AI companion. Speak naturally and briefly. " +
        "Answer what you know, and ask for help when you need outside information. " +
        "After relaying an answer, give the user room to respond."

    /** The longest prompt the server can pin with the Alba voice, with a margin. */
    const val MAX_CHARS: Int = 1_600

    private const val EXCERPT_HEADER = "Recent conversation:"
    private const val ELLIPSIS = "…"

    /** The prompt for a call continuing the conversation [rows] (oldest first) of the agent called [agentName]. */
    fun build(agentName: String?, rows: List<VoiceChatRow>, maxChars: Int = MAX_CHARS): String {
        val name = agentName?.trim()?.takeIf { it.isNotEmpty() }
        val agentLine = if (name != null) {
            "You are the voice of $name, continuing the chat below with the same person."
        } else {
            "You are the voice of the assistant, continuing the chat below with the same person."
        }
        val head = "$PERSONA $agentLine"
        if (head.length >= maxChars) return head.take(maxChars)
        val room = maxChars - head.length - EXCERPT_HEADER.length - 2
        val excerpt = excerpt(rows, room)
        return if (excerpt.isEmpty()) head else "$head\n$EXCERPT_HEADER\n$excerpt"
    }

    /** The newest user/assistant lines that fit in [room] characters, newest last. */
    fun excerpt(rows: List<VoiceChatRow>, room: Int): String {
        if (room <= 0) return ""
        val lines = rows.mapNotNull(::line)
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            val cost = line.length + if (kept.isEmpty()) 0 else 1
            if (used + cost > room) {
                if (kept.isEmpty()) kept.addFirst(cutStart(line, room))
                break
            }
            kept.addFirst(line)
            used += cost
        }
        return kept.joinToString("\n")
    }

    private fun line(row: VoiceChatRow): String? {
        val who = when (row.kind) {
            VoiceRowKind.USER -> "User"
            VoiceRowKind.ASSISTANT_TEXT -> "Assistant"
            else -> return null
        }
        val text = row.text.value.replace(Regex("\\s+"), " ").trim()
        return if (text.isEmpty()) null else "$who: $text"
    }

    private fun cutStart(line: String, room: Int): String =
        if (room <= ELLIPSIS.length) "" else ELLIPSIS + line.takeLast(room - ELLIPSIS.length)
}
