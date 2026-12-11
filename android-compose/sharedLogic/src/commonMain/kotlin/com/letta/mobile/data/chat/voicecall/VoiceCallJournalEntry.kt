package com.letta.mobile.data.chat.voicecall

import kotlin.time.Instant

/**
 * Reads the user message the host files in a conversation when a live voice call ends (the host's `VoiceCallJournal`):
 *
 * ```
 * <voice_call call="<id>" started="<ISO instant>" ended="<ISO instant>">
 * <one line telling the agent what the block is>
 * [the start of the call is omitted]        (only when the call was too long to keep whole)
 * [mm:ss] user: <words>
 * [mm:ss] you (voice): <words>[ [cut off]]
 * </voice_call>
 * ```
 *
 * The header carries exactly these three attributes in this order, and the block is the whole message apart from any
 * complete `<system-reminder>` envelopes a runtime wrapped around it (the chat scrubs those from every user row). The line
 * after the header is addressed to the agent and is never shown. Every other line must be a transcript line or the
 * omission marker, with at least one transcript line. Anything else (a missing attribute, an unreadable instant, an end
 * before the start, an unknown line, no line at all) makes the message not a journal entry, so it is shown as written
 * rather than partly dropped. These raw strings are the wire boundary: nothing outside this object reads them.
 */
object VoiceCallJournalEntry {
    private const val TAG = "voice_call"
    private const val USER_LABEL = "user"
    private const val CUT_SUFFIX = " [cut off]"
    private const val OMITTED = "[the start of the call is omitted]"
    private const val SECONDS_PER_MINUTE = 60L
    private const val MILLIS_PER_SECOND = 1_000L
    private const val BODY = 4

    private val reminder = Regex("<system-reminder>[\\s\\S]*?</system-reminder>", RegexOption.IGNORE_CASE)

    /** The header the host writes (call, start and end, in that order), the body, the closing tag; nothing else. */
    private val block = Regex(
        "^\\s*<$TAG call=\"([^\"<>\\n]+)\" started=\"([^\"<>\\n]+)\" ended=\"([^\"<>\\n]+)\">\\n([\\s\\S]*)\\n</$TAG>\\s*$",
    )
    private val line = Regex("^\\[(\\d{1,4}):([0-5]\\d)] (user|you \\(voice\\)): (.*)$")

    /** Whether [text] carries a journal entry's opening tag at all (a cheap test before [parse]). */
    fun looksLikeEntry(text: String): Boolean = text.contains("<$TAG")

    /** The call [text] records; null when [text] is not a well-formed journal entry. */
    fun parse(text: String): VoiceCallRecord? {
        if (!looksLikeEntry(text)) return null
        val match = block.find(reminder.replace(text, "")) ?: return null
        val (callId, startedRaw, endedRaw) = match.destructured
        if (callId.isBlank()) return null
        val started = instantOrNull(startedRaw) ?: return null
        val ended = instantOrNull(endedRaw) ?: return null
        if (ended < started) return null
        // The first body line is the agent's instruction. The host files no call that said nothing, so a block without a
        // single transcript line is someone's own words, which stay theirs.
        val rest = match.groupValues[BODY].lines().drop(1)
        val omitted = rest.firstOrNull() == OMITTED
        val lines = (if (omitted) rest.drop(1) else rest).map { raw -> lineOf(raw) ?: return null }
        if (lines.isEmpty()) return null
        return VoiceCallRecord(callId, started, ended, lines, startOmitted = omitted)
    }

    private fun lineOf(raw: String): VoiceCallLine? {
        val match = line.find(raw) ?: return null
        val (minutes, seconds, who, words) = match.destructured
        val speaker = if (who == USER_LABEL) VoiceCallSpeaker.USER else VoiceCallSpeaker.VOICE
        val cut = speaker == VoiceCallSpeaker.VOICE && words.endsWith(CUT_SUFFIX)
        val atMs = (minutes.toLong() * SECONDS_PER_MINUTE + seconds.toLong()) * MILLIS_PER_SECOND
        return VoiceCallLine(speaker, atMs, if (cut) words.removeSuffix(CUT_SUFFIX) else words, cut)
    }

    private fun instantOrNull(raw: String): Instant? = runCatching { Instant.parse(raw) }.getOrNull()
}
