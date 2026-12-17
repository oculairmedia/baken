package com.letta.mobile.data.voice.responder

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.speech.SentenceChunker
import com.letta.mobile.data.voice.tone.ToneCueStream
import com.letta.mobile.data.voice.tone.TonePiece
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Decides which conversation rows, during a voice call, are replies the agent produced that no
 * spoken utterance asked for (the answer to a mailbox request landing later, seen only in chat),
 * and what of each is said aloud.
 *
 * A row is admitted only when it is plain assistant text of the call's own conversation and agent,
 * was not in the conversation when the call started ([start]) and was not created before
 * [callStart] (history loaded during the call), does not belong to a run a message of this client
 * started (a reply already followed, spoken or typed: [VoiceChatState.startedRuns]), and is not
 * blank once the software's `<system-reminder>` envelopes are removed. Reasoning, tool rows,
 * errors, the person's rows and the notices delivered to the agent as user or system turns are
 * never admitted. Each row is decided once, by its key: a row admitted, or ruled out, is never
 * offered again, whatever it grows into; nor is a row whose text matches one already there at the
 * start or already offered (the same message re-keyed when the streaming row is confirmed).
 *
 * A row is offered only once it is complete ([ready]): a later row follows it, or the caller saw it
 * unchanged for a while ([settled]). What is offered is its first sentences ([concise]).
 *
 * Not thread-safe: one admission serves one call's collection.
 */
internal class FollowUpAdmission(
    start: VoiceChatState,
    private val callStart: Instant,
    private val agentId: String?,
    private val maxSentences: Int = DEFAULT_MAX_SENTENCES,
    private val maxCharacters: Int = DEFAULT_MAX_CHARACTERS,
) {
    private val conversation = start.conversation
    private val decided = start.rows.mapTo(mutableSetOf()) { it.key }

    /** The plain text of every assistant row seen at the start or offered: a row re-keyed on confirmation is not offered again. */
    private val promptedText = mutableMapOf<VoiceRowKey, String>()
    private val said = start.rows.filter { it.kind == VoiceRowKind.ASSISTANT_TEXT }.mapTo(mutableSetOf()) { plain(it.text) }

    /**
     * The follow-ups to speak in [state], in conversation order: the complete rows when
     * [settled] is false, and every admissible row (the stream paused) when it is true.
     */
    fun ready(state: VoiceChatState, settled: Boolean): List<VoiceText> {
        if (conversation != null && state.conversation != conversation) return emptyList()
        val prompted = state.startedRuns.values.flatten().toSet()
        state.rows
            .filter { it.kind == VoiceRowKind.ASSISTANT_TEXT && it.runId in prompted }
            .forEach { promptedText[it.key] = plain(it.text) }
        val last = state.rows.lastIndex
        return state.rows.mapIndexedNotNull { index, row ->
            if (row.key in decided) return@mapIndexedNotNull null
            val complete = settled || index < last
            when {
                !candidate(row) || row.runId in prompted -> null.also { decided += row.key }
                !complete -> null
                repeats(plain(row.text)) -> null.also { decided += row.key }
                else -> concise(row.text).also { decided += row.key }
            }
        }
    }

    /** Assistant text of this conversation's agent, written during the call. */
    private fun candidate(row: VoiceChatRow): Boolean {
        if (row.kind != VoiceRowKind.ASSISTANT_TEXT) return false
        if (agentId != null && row.agentId != null && row.agentId != agentId) return false
        return row.createdAt?.let { it >= callStart - CLOCK_SKEW } ?: true
    }

    /** [text] without the software's reminder envelopes (the same envelopes the timeline strips). */
    private fun plain(text: VoiceText): String = text.value.replace(ENVELOPE, "").trim()

    /**
     * Whether [text] is a message already there, spoken or offered under another key: equal to it, or
     * one of the two a prefix of the other (a streaming row offered, then confirmed under its own id).
     * Records [text] as offered when it is not.
     */
    private fun repeats(text: String): Boolean {
        val known = said + promptedText.values
        if (text.isNotBlank() && known.any { it.isNotBlank() && (it.startsWith(text) || text.startsWith(it)) }) return true
        said += text
        return false
    }

    /** The first sentences of [text], envelopes removed; null when nothing speakable is left. */
    private fun concise(text: VoiceText): VoiceText? {
        val words = plain(text)
        if (words.isBlank()) return null
        val spoken = ToneCueStream().run { push(words) + finish() }.filterIsInstance<TonePiece.Words>().joinToString("") { it.text }
        val sentences = SentenceChunker().run { push(VoiceText(spoken)) + flush() }
        val kept = mutableListOf<String>()
        for (sentence in sentences.map { it.value.trim() }.filter { it.isNotEmpty() }) {
            val length = kept.sumOf { it.length + 1 } + sentence.length
            if (kept.size == maxSentences || (kept.isNotEmpty() && length > maxCharacters)) break
            kept += sentence
        }
        return kept.joinToString(" ").takeIf { it.isNotBlank() }?.let(::VoiceText)
    }

    private companion object {
        const val DEFAULT_MAX_SENTENCES = 2
        const val DEFAULT_MAX_CHARACTERS = 280

        val ENVELOPE = Regex("<(system|skill)-reminder>[\\s\\S]*?</\\1-reminder>\\s*")

        /** How far the server's clock may be behind the device's for a fresh row. */
        val CLOCK_SKEW = 2.minutes
    }
}
