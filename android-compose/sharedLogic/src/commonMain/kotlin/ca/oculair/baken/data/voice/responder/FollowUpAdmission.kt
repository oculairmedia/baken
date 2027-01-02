package ca.oculair.baken.data.voice.responder

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.speech.SentenceChunker
import ca.oculair.baken.data.voice.tone.ToneCueStream
import ca.oculair.baken.data.voice.tone.TonePiece
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * What replies whose run was never attributed may have produced: every row after each of their
 * [messages] up to the next of the person's rows, whatever run it names (an answer streams right
 * after its message, however late), and the [runs] of those rows and the runs in flight that no
 * sent message claimed when attribution gave up. None of it is ever offered as a follow-up: it may
 * answer the person's own words.
 */
internal data class Unattributed(
    val messages: Set<ClientMessageId> = emptySet(),
    val runs: Set<VoiceRunId> = emptySet(),
) {
    operator fun plus(other: Unattributed): Unattributed = Unattributed(messages + other.messages, runs + other.runs)

    /** The rows of [state] after each of [messages], up to the next of the person's rows: any of them may answer it. */
    fun answerSpan(state: VoiceChatState): List<VoiceRowKey> = messages.flatMap { id ->
        val after = state.rows.dropWhile { it.clientMessageId != id }.drop(1)
        after.takeWhile { it.kind != VoiceRowKind.USER }.map { it.key }
    }
}

/**
 * Decides which conversation rows, during a voice call, are replies the agent produced that no
 * spoken utterance asked for (the answer to a mailbox request landing later, seen only in chat),
 * and what of each is said aloud.
 *
 * A row is admitted only when it is plain assistant text of the call's own conversation and agent,
 * was not in the conversation when the call started ([start]) and was not created before
 * [callStart] (history loaded during the call), does not belong to a run a message of this client
 * started (a reply already followed, spoken or typed: [VoiceChatState.startedRuns]), and is not
 * blank once the software's `<system-reminder>` envelopes are removed (an envelope not closed yet
 * hides everything after its opening tag), and does not belong to what a reply whose run was never
 * attributed may have produced ([Unattributed]). Reasoning, tool rows,
 * errors, the person's rows and the notices delivered to the agent as user or system turns are
 * never admitted. Each row is decided once, by its key: a row admitted, or ruled out, is never
 * offered again, whatever it grows into; nor is a row whose text matches one already there at the
 * start or already offered (the same message re-keyed when the streaming row is confirmed).
 *
 * A row is offered only once it is complete ([ready]): a later row follows it, or the caller saw it
 * unchanged for a while ([settled]). What is offered is its first sentences ([concise]), counted
 * once markup is removed.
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
    private val historical = start.startedRuns.keys
    private val decided = start.rows.mapTo(mutableSetOf()) { it.key }

    /** The runs of the messages the person sent before this admission started: their rows are the replies read as they stream. */
    private val typed: Set<VoiceRunId> = start.startedRuns.values.flatten().toSet()

    /** The sentences already taken from each typed reply's row, in order. */
    private val read = mutableMapOf<VoiceRunId, List<String>>()

    /** The plain text of every assistant row seen at the start or offered: a row re-keyed on confirmation is not offered again. */
    private val promptedText = mutableMapOf<VoiceRowKey, String>()
    private val said = start.rows.filter { it.kind == VoiceRowKind.ASSISTANT_TEXT }.mapTo(mutableSetOf()) { plain(it.text) }

    /**
     * The follow-ups to speak in [state], in conversation order: the complete rows when
     * [settled] is false, and every admissible row (the stream paused) when it is true.
     */
    fun ready(state: VoiceChatState, settled: Boolean, unattributed: Unattributed = Unattributed()): List<VoiceText> {
        if (conversation != null && state.conversation != conversation) return emptyList()
        decided += unattributed.answerSpan(state)
        val prompted = notePrompted(state, unattributed.runs)
        val last = state.rows.lastIndex
        val spoken = mutableListOf<VoiceText>()
        for (index in state.rows.indices) {
            val row = state.rows[index]
            val typedRun: VoiceRunId? = row.runId
            val theirs = typedRun != null && typed.contains(typedRun)
            if (theirs) {
                val sentence = rowSentences(row)
                if (sentence != null) spoken.add(sentence)
            } else if (index <= last) {
                val complete = settled || index < last
                val piece = decide(row, prompted, complete)
                if (piece != null) spoken.add(piece)
            }
        }
        return spoken
    }

    /**
     * What a reply the person typed says now: the sentence its row has that was not said yet, so a
     * typed reply is read sentence by sentence as it streams, like a spoken turn's answer, through
     * the loop's own speech queue (never two at once); one sentence is offered per pass. The row is read again whole once its run is
     * over, to say anything that never arrived as a sentence; a sentence is said once, and the same
     * reply is never said twice, whatever its row is re-keyed to.
     */
    private fun rowSentences(row: VoiceChatRow): VoiceText? {
        val run = row.runId ?: return null
        val text = plain(row.text)
        if (text.isBlank() || decided.contains(row.key) || !candidate(row) || repeats(text)) return null
        val sentences = sentencesOf(text)
        val said = read[run].orEmpty()
        val streamed = sentences.size >= said.size && sentences.subList(0, said.size) == said
        val fresh = if (streamed) sentences.subList(said.size, sentences.size) else sentences
        if (fresh.isEmpty()) return null
        // Only what has streamed is remembered: a row that lost text (re-keyed) is read again from its start.
        if (streamed) read[run] = sentences
        return fresh.first().takeIf { it.isNotBlank() }?.let(::VoiceText)
    }

    /**
     * The runs a message of this client started, or that a reply never attributed may have produced
     * ([unattributed]); the plain text of their assistant rows is remembered.
     */
    private fun notePrompted(state: VoiceChatState, unattributed: Set<VoiceRunId>): Set<VoiceRunId> {
        val prompted = state.startedRuns.filterKeys { it in historical }.values.flatten().toSet() + unattributed
        state.rows
            .filter { it.kind == VoiceRowKind.ASSISTANT_TEXT && it.runId in prompted }
            .forEach { promptedText[it.key] = plain(it.text) }
        return prompted
    }

    /** What [row] is offered as, once: null while it is not complete, and for a row ruled out. */
    private fun decide(row: VoiceChatRow, prompted: Set<VoiceRunId>, complete: Boolean): VoiceText? = when {
        row.key in decided -> null
        !candidate(row) || row.runId in prompted -> ruleOut(row)
        !complete -> null
        repeats(plain(row.text)) -> ruleOut(row)
        else -> concise(row.text).also { decided += row.key }
    }

    private fun ruleOut(row: VoiceChatRow): VoiceText? {
        decided += row.key
        return null
    }

    /** Assistant text of this conversation's agent, written during the call. */
    private fun candidate(row: VoiceChatRow): Boolean {
        if (row.kind != VoiceRowKind.ASSISTANT_TEXT) return false
        return !otherAgent(row) && !beforeCall(row)
    }

    /** Whether [row] names an agent, and it is not the call's. */
    private fun otherAgent(row: VoiceChatRow): Boolean {
        val author = row.agentId ?: return false
        return agentId != null && author != agentId
    }

    /** Whether [row] was created before the call started (allowing for the server's clock). */
    private fun beforeCall(row: VoiceChatRow): Boolean = row.createdAt?.let { it < callStart - CLOCK_SKEW } ?: false

    /**
     * [text] without the software's reminder envelopes (the same envelopes the timeline strips); an
     * envelope still open (its closing tag has not streamed yet) takes everything after it.
     */
    private fun plain(text: VoiceText): String = text.value.replace(ENVELOPE, "").replace(OPEN_ENVELOPE, "").trim()

    /**
     * Whether [text] is a message already there, spoken or offered under another key: equal to it, or
     * one of the two a prefix of the other (a streaming row offered, then confirmed under its own id).
     * Records [text] as offered when it is not.
     */
    private fun repeats(text: String): Boolean {
        if (text.isNotBlank() && (said + promptedText.values).any { overlaps(it, text) }) return true
        said += text
        return false
    }

    private fun overlaps(known: String, text: String): Boolean =
        known.isNotBlank() && (known.startsWith(text) || text.startsWith(known))

    /** The first sentences of [text], envelopes removed; null when nothing speakable is left. */
    private fun concise(text: VoiceText): VoiceText? {
        val words = plain(text)
        if (words.isBlank()) return null
        return firstSentences(sentencesOf(words)).joinToString(" ").takeIf { it.isNotBlank() }?.let(::VoiceText)
    }

    /**
     * The sentences of [words] once the tone cues and the markup are taken out. The chunker never
     * ends a sentence inside markup (a link's text), so the text is cleaned in a first pass and
     * split into sentences in a second, over the clean text.
     */
    private fun sentencesOf(words: String): List<String> {
        val spoken = ToneCueStream().run { push(words) + finish() }.filterIsInstance<TonePiece.Words>().joinToString("") { it.text }
        return sentenceChunks(sentenceChunks(spoken).joinToString("\n"))
    }

    /** The leading [sentences] that fit the sentence and character budgets (at least one when there is any). */
    private fun firstSentences(sentences: List<String>): List<String> {
        val kept = mutableListOf<String>()
        for (sentence in sentences) {
            if (full(kept, sentence)) break
            kept += sentence
        }
        return kept
    }

    /** Whether adding [next] to [kept] would exceed a budget. */
    private fun full(kept: List<String>, next: String): Boolean {
        if (kept.size == maxSentences) return true
        return kept.isNotEmpty() && kept.sumOf { it.length + 1 } + next.length > maxCharacters
    }

    private companion object {
        const val DEFAULT_MAX_SENTENCES = 2
        const val DEFAULT_MAX_CHARACTERS = 280

        val ENVELOPE = Regex("<(system|skill)-reminder>[\\s\\S]*?</\\1-reminder>\\s*")

        /** An envelope whose closing tag has not arrived: everything from its opening tag on. */
        val OPEN_ENVELOPE = Regex("<(system|skill)-reminder>[\\s\\S]*$")

        /** How far the server's clock may be behind the device's for a fresh row. */
        val CLOCK_SKEW = 2.minutes
    }
}

/** [text] cut into the chunker's segments (sentences, markup cleaned), trimmed, none empty. */
private fun sentenceChunks(text: String): List<String> =
    SentenceChunker().run { push(VoiceText(text)) + flush() }.map { it.value.trim() }.filter { it.isNotEmpty() }
