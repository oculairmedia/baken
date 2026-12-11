package com.letta.mobile.data.chat.voicecall

import androidx.compose.runtime.Immutable
import kotlin.time.Instant

/** Who spoke one line of a live voice call: the person, or the agent through its voice. */
enum class VoiceCallSpeaker {
    /** The person on the call. */
    USER,

    /** The agent, speaking through its live voice. */
    VOICE,
}

/**
 * One line of a live voice call: who spoke, when ([atMs] after the call began) and the words. [cutOff] marks a reply the
 * person talked over: its words are what was said before the cut.
 */
@Immutable
data class VoiceCallLine(
    val speaker: VoiceCallSpeaker,
    val atMs: Long,
    val text: String,
    val cutOff: Boolean = false,
)

/**
 * A finished live voice call as its journal entry in the conversation records it: the call's id, when it started and
 * ended, and what was said, oldest first. [startOmitted] is true when the entry kept only the newest part of a long call.
 * Read from the entry by [VoiceCallJournalEntry.parse]; the entry's wire text never leaves that parser.
 */
@Immutable
data class VoiceCallRecord(
    val callId: String,
    val startedAt: Instant,
    val endedAt: Instant,
    val lines: List<VoiceCallLine>,
    val startOmitted: Boolean = false,
) {
    /** How long the call lasted; never negative. */
    val durationMs: Long get() = (endedAt - startedAt).inWholeMilliseconds.coerceAtLeast(0L)
}
