package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallNote
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.firstSentence
import ca.oculair.baken.data.model.MessageId

private const val NEWEST_ALWAYS = 4
private const val TRIVIAL_TOKENS = 5

internal enum class TranscriptRole(val label: String) {
    User("User"),
    Assistant("Assistant"),
}

/** One chat turn in plain text, oldest first inside a [LiveTranscript]. */
internal data class TranscriptSpan(val role: TranscriptRole, val message: MessageId, val text: String) {
    fun render(): String = "${role.label}: ${text.oneLine()}"
    val tokens: Tokens get() = Tokens.of(text)
}

/** A turn's place in the transcript, oldest first. */
@JvmInline
internal value class TurnIndex(val position: Int)

/** Some of a transcript's turns, by position: the ones a model judged essential, or the ones the recent turns left out. */
@JvmInline
internal value class TurnSet(val turns: Set<TurnIndex>) {
    constructor(positions: Collection<Int>) : this(positions.map(::TurnIndex).toSet())

    /** Newest first. */
    fun newestFirst(): List<TurnIndex> = turns.sortedByDescending { it.position }

    /** Oldest first. */
    fun inChatOrder(): List<TurnIndex> = turns.sortedBy { it.position }

    operator fun contains(turn: TurnIndex) = turn in turns

    companion object {
        val NONE = TurnSet(emptySet<TurnIndex>())
    }
}

/** The conversation's own title, the first thing the summary says. */
@JvmInline
internal value class Title(val text: String)

/** How informative an older turn is, for the summary's choice of which to keep. */
@JvmInline
internal value class GistScore(val points: Int) : Comparable<GistScore> {
    override fun compareTo(other: GistScore) = points.compareTo(other.points)

    companion object {
        val NONE = GistScore(0)
    }
}

/**
 * The readable turns of a snapshot, oldest first, the newest compaction summary if the window holds one, and the journaled
 * voice [calls] between the turns.
 */
internal data class LiveTranscript(
    val spans: List<TranscriptSpan>,
    val compaction: String? = null,
    val calls: List<VoiceCallNote> = emptyList(),
) {
    /**
     * Invariant ANSWERED_QUESTION_IS_NEVER_THE_LAST_TURN: the quoted turns never end on a user turn the chat has moved past. A
     * typed question the chat answered is followed by its answer, which is newer and always quoted; one followed only by a voice
     * call (the newest thing in the chat) was taken up there, so the person's trailing turns before that call are not quoted
     * (they may still be summarised). Only the turns before this position may be quoted.
     */
    val quotable: Int get() = if (calls.none { it.after == spans.size }) spans.size else spans.size - trailingUserTurns()

    private fun trailingUserTurns() = spans.asReversed().takeWhile { it.role == TranscriptRole.User }.size
}

/**
 * What a voice call is told about the chat: a running [summary] of what is no longer quoted, and the most recent
 * turns [evidence] verbatim. Either may be absent; together they never exceed the [HandoffBudget].
 */
internal data class LiveHandoff(val summary: String?, val evidence: String?) {
    val tokens: Tokens get() = Tokens(listOfNotNull(summary, evidence).sumOf(::estimateTokens))
    val isEmpty: Boolean get() = summary == null && evidence == null
}

/**
 * Summary-first handoff: the newest turns verbatim (newest-first fill, turns the model judged essential kept even when
 * old), and a bounded deterministic summary of everything that did not fit: the conversation title, the compaction
 * summary, and the gists of the most informative older turns. Nothing here calls a model. Every size comes from [budget].
 */
internal fun composeHandoff(
    transcript: LiveTranscript,
    title: Title?,
    budget: HandoffBudget = HandoffBudget.DEFAULT,
    pinned: TurnSet = TurnSet.NONE,
): LiveHandoff {
    val evidence = RecentTurns(transcript.spans.subList(0, transcript.quotable), budget)
    evidence.keepPinned(TurnSet(pinned.turns.filter { it.position < transcript.quotable }.toSet()))
    evidence.fillNewestFirst()
    val older = TurnSet(transcript.spans.indices.filter { it !in evidence.chosen })
    return LiveHandoff(Summary(transcript, budget).of(title, older), evidence.text().ifEmpty { null })
}

/** The recent turns that fit the evidence share of the budget, built up one turn at a time. */
private class RecentTurns(private val spans: List<TranscriptSpan>, private val budget: HandoffBudget) {
    val chosen = sortedSetOf<Int>()
    private val lines = HashMap<Int, String>()

    fun text(extra: TurnIndex? = null) =
        (chosen + listOfNotNull(extra?.position)).sorted().joinToString("\n") { lines.getValue(it) }

    private fun take(turn: TurnIndex): Boolean {
        val room = minOf(budget.span, budget.evidence - Tokens.of(text()) - Tokens(1))
        val line = if (room < budget.minSpan) null else boundedLine(spans[turn.position], room, budget)
        // The estimate is not additive (it rounds up over the whole text), so the joined text is what is held to budget.
        if (line == null || fitsWith(turn, line).not()) return false
        chosen += turn.position
        return true
    }

    private fun fitsWith(turn: TurnIndex, line: String): Boolean {
        lines[turn.position] = line
        val fits = Tokens.of(text(turn)) <= budget.evidence
        if (!fits) lines.remove(turn.position)
        return fits
    }

    fun keepPinned(pinned: TurnSet) {
        var used = Tokens(0)
        for (turn in pinned.newestFirst()) {
            val cost = Tokens.of(boundedLine(spans[turn.position], budget.span, budget).orEmpty()) + Tokens(1)
            if (used + cost <= budget.pinned && take(turn)) used += cost
        }
    }

    /** Newest first, and the first turn that no longer fits ends the fill: older ones would only leave gaps. */
    fun fillNewestFirst() {
        for (position in spans.indices.reversed()) {
            val turn = TurnIndex(position)
            if (isWorthTaking(turn) && !take(turn)) return
        }
    }

    private fun isWorthTaking(turn: TurnIndex) = turn.position !in chosen && worthQuoting(turn)

    private fun worthQuoting(turn: TurnIndex) =
        spans.size - turn.position <= NEWEST_ALWAYS || spans[turn.position].tokens >= Tokens(TRIVIAL_TOKENS)
}

/** The summary of what the recent turns do not quote, held to the summary share of the budget. */
private class Summary(private val transcript: LiveTranscript, private val budget: HandoffBudget) {
    private val parts = mutableListOf<String>()

    // The estimate rounds up over a whole text, so the joined summary, not the sum of its parts, is held to budget.
    private fun fits(extra: List<String>) = Tokens.of((parts + extra).joinToString(" ")) <= budget.summary

    private fun add(part: String) {
        if (part.isNotBlank() && fits(listOf(part))) parts += part
    }

    fun of(title: Title?, older: TurnSet): String? {
        title?.let { add("Topic: ${it.text.trimEnd('.')}.") }
        transcript.compaction?.let { add("Earlier summary: ${firstSentence(it.oneLine()).clipHead(budget.compaction)}") }
        parts += calls()
        gists(older).forEach { parts += it }
        return parts.joinToString(" ").ifEmpty { null }
    }

    /** The voice calls that fit, the newest first to be kept, in chat order. */
    private fun calls(): List<String> {
        val kept = mutableListOf<String>()
        for (note in transcript.calls.asReversed().mapNotNull { noteLine(it, budget) }) {
            if (fits(listOf(note) + kept)) kept.add(0, note)
        }
        return kept
    }

    /** The highest-scoring older turns that fit, taken in rank order and each re-checked with those already taken, then in chat order. */
    private fun gists(older: TurnSet): List<String> {
        val ranked = older.inChatOrder().map { it to gistScore(transcript.spans[it.position], budget) }
            .filter { it.second > GistScore.NONE }
            .sortedWith(compareByDescending<Pair<TurnIndex, GistScore>> { it.second }.thenByDescending { it.first.position })
            .map { it.first }
        val taken = mutableListOf<TurnIndex>()
        for (turn in ranked) {
            if (fits(gistsOf(taken + turn))) taken += turn
        }
        return gistsOf(taken)
    }

    private fun gistsOf(turns: List<TurnIndex>) =
        TurnSet(turns.toSet()).inChatOrder().map { gistOf(transcript.spans[it.position], budget) }
}

/** A past call as one line that reads as over and settled; null when nothing said on it is told. */
private fun noteLine(note: VoiceCallNote, budget: HandoffBudget): String? {
    val raised = note.raised.asTopics()?.let { "Earlier voice call, over and nothing pending: the user raised $it." }
    val told = note.told.asTopics()?.let {
        // A call can end after the voice's first answer, before the user said anything on it.
        if (raised == null) "Earlier voice call, over and nothing pending: you told them $it." else "You told them on that call: $it."
    }
    return listOfNotNull(raised, told).map { it.clipHead(budget.gist) }.ifEmpty { null }?.joinToString(" ")
}

private fun List<String>.asTopics(): String? =
    joinToString("; ") { it.oneLine().telegraphic().trimEnd('.', '?', '!') }.ifEmpty { null }

private fun gistScore(span: TranscriptSpan, budget: HandoffBudget): GistScore {
    val size = minOf(span.tokens, budget.gistScoreCap)
    if (size < budget.minGist) return GistScore.NONE
    return when (span.role) {
        TranscriptRole.User -> GistScore(size.count + if (span.text.asksSomething()) QUESTION_BONUS else 0)
        TranscriptRole.Assistant -> GistScore(size.count / ASSISTANT_DIVISOR)
    }
}

private fun String.asksSomething() = contains('?') || contains('\uff1f')

private const val QUESTION_BONUS = 8
private const val ASSISTANT_DIVISOR = 4

private fun gistOf(span: TranscriptSpan, budget: HandoffBudget): String =
    "${span.role.label}: ${span.text.oneLine().telegraphic().clipHead(budget.gist)}"

/** Drops English filler words so a gist spends its few tokens on content; negations stay, other languages are untouched. */
internal fun String.telegraphic(): String =
    split(' ').filterNot { word -> word.trim(',', '.', ';', ':', '!', '?').lowercase() in FILLER }.joinToString(" ")

private val FILLER = setOf(
    "a", "an", "the", "to", "of", "is", "are", "was", "be", "we", "you", "i", "it", "that", "this", "can", "could", "would",
    "will", "should", "please", "and", "but", "so", "then", "do", "does", "have", "has", "my", "our", "your", "for", "on",
    "in", "at", "with", "as", "just", "need", "like", "also", "me", "us", "let's", "lets", "ok", "okay", "yes", "hi", "hello",
)

/** One plain line: no line breaks and no markdown emphasis, which costs tokens in a pinned prompt and means nothing aloud. */
internal fun String.oneLine(): String = trim().replace(emphasis, "").replace(Regex("\\s+"), " ")

private val emphasis = Regex("\\*{1,3}|_{2,3}|`")

/** How a clipped text is cut to fit: from the middle (both ends survive) or at the end (a gist reads from its start). */
internal enum class Clip {
    Middle {
        override fun cut(points: IntArray, count: Int): String {
            val head = (count + 1) / 2
            val tail = count / 2
            return String(points, 0, head) + "..." + String(points, points.size - tail, tail)
        }
    },
    End {
        override fun cut(points: IntArray, count: Int): String = String(points, 0, count).trimEnd() + "..."
    };

    abstract fun cut(points: IntArray, count: Int): String

    /** [text] cut so it fits [max]; unchanged when it already does, empty when not even the ellipsis fits. */
    fun fit(text: String, max: Tokens): String {
        if (Tokens.of(text) <= max) return text
        val points = text.codePoints().toArray()
        var best = 0
        var low = 1
        var high = points.size
        while (low <= high) {
            val count = (low + high) / 2
            if (Tokens.of(cut(points, count)) <= max) { best = count; low = count + 1 } else high = count - 1
        }
        return if (best == 0) "" else cut(points, best)
    }
}

internal fun String.clipTokens(max: Tokens): String = Clip.Middle.fit(this, max)

internal fun String.clipHead(max: Tokens): String = Clip.End.fit(this, max)

private fun boundedLine(span: TranscriptSpan, max: Tokens, budget: HandoffBudget): String? {
    val full = span.render()
    if (Tokens.of(full) <= max) return full
    val prefix = "${span.role.label}: "
    val room = max - Tokens.of(prefix) - Tokens(1)
    val body = listDigest(span.text, room, budget) ?: span.text.oneLine().clipTokens(room)
    return if (body.isEmpty()) null else prefix + body
}

private val listItem = Regex("^\\s*(?:\\d{1,2}[.):]|[-*\u2022])\\s+(.+)$")

/**
 * A long answer that lists alternatives keeps the lead-in and every item, each cut short, because "the second one"
 * needs all of them; null when the text is not a list or even the shortened list does not fit.
 */
private fun listDigest(text: String, max: Tokens, budget: HandoffBudget): String? {
    val lines = text.trim().lines()
    val items = lines.mapNotNull { listItem.matchEntire(it)?.groupValues?.get(1) }
    if (items.size < 2) return null
    val lead = lines.take(lines.indexOfFirst { listItem.matches(it) }).joinToString(" ").oneLine()
    for (perItem in generateSequence(budget.item) { it - Tokens(2) }.takeWhile { it >= budget.minItem }) {
        val numbered = items.mapIndexed { index, item -> "${index + 1}) ${item.oneLine().clipHead(perItem)}" }
        val head = lead.clipHead(minOf(perItem, budget.lead)).takeIf { it.isNotEmpty() }
        val digest = (listOfNotNull(head) + numbered).joinToString("; ")
        if (Tokens.of(digest) <= max) return digest
    }
    return null
}
