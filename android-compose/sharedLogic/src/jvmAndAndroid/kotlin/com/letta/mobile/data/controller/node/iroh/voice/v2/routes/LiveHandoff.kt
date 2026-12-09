package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.firstSentence
import com.letta.mobile.data.model.MessageId

private const val NEWEST_ALWAYS = 4
private const val TRIVIAL_TOKENS = 5

internal enum class TranscriptRole(val label: String) {
    User("User"),
    Assistant("Assistant"),
}

/** One chat turn in plain text, oldest first inside a [LiveTranscript]. */
internal data class TranscriptSpan(val role: TranscriptRole, val message: MessageId, val text: String) {
    fun render(): String = "${role.label}: ${oneLine(text)}"
}

/** The readable turns of a snapshot, oldest first, and the newest compaction summary if the window holds one. */
internal data class LiveTranscript(val spans: List<TranscriptSpan>, val compaction: String? = null)

/**
 * What a voice call is told about the chat: a running [summary] of what is no longer quoted, and the most recent
 * turns [evidence] verbatim. Either may be absent; together they never exceed the [ContextBudget].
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
    title: String?,
    budget: ContextBudget = ContextBudget.DEFAULT,
    pinned: Set<Int> = emptySet(),
): LiveHandoff {
    val evidence = RecentTurns(transcript.spans, budget)
    evidence.keepPinned(pinned)
    evidence.fillNewestFirst()
    val older = transcript.spans.indices.filter { it !in evidence.chosen }
    return LiveHandoff(Summary(transcript, budget).of(title, older), evidence.text().ifEmpty { null })
}

/** The recent turns that fit the evidence share of the budget, built up one turn at a time. */
private class RecentTurns(private val spans: List<TranscriptSpan>, private val budget: ContextBudget) {
    val chosen = sortedSetOf<Int>()
    private val lines = HashMap<Int, String>()

    fun text(extra: Int? = null) = (chosen + listOfNotNull(extra)).sorted().joinToString("\n") { lines.getValue(it) }

    private fun take(index: Int): Boolean {
        val room = minOf(budget.span, budget.evidence - Tokens.of(text()) - Tokens(1))
        if (room < budget.minSpan) return false
        lines[index] = boundedLine(spans[index], room, budget) ?: return false
        // The estimate is not additive (it rounds up over the whole text), so the joined text is what is held to budget.
        if (Tokens.of(text(index)) > budget.evidence) { lines.remove(index); return false }
        chosen += index
        return true
    }

    fun keepPinned(pinned: Set<Int>) {
        var used = Tokens(0)
        for (index in pinned.sortedDescending()) {
            val cost = Tokens.of(boundedLine(spans[index], budget.span, budget).orEmpty()) + Tokens(1)
            if (used + cost <= budget.pinned && take(index)) used += cost
        }
    }

    /** Newest first, and the first turn that no longer fits ends the fill: older ones would only leave gaps. */
    fun fillNewestFirst() {
        for (index in spans.indices.reversed()) {
            if (index !in chosen && worthQuoting(index) && !take(index)) return
        }
    }

    private fun worthQuoting(index: Int) = spans.size - index <= NEWEST_ALWAYS || Tokens.of(spans[index].text) >= Tokens(TRIVIAL_TOKENS)
}

/** The summary of what the recent turns do not quote, held to the summary share of the budget. */
private class Summary(private val transcript: LiveTranscript, private val budget: ContextBudget) {
    private val parts = mutableListOf<String>()

    // The estimate rounds up over a whole text, so the joined summary, not the sum of its parts, is held to budget.
    private fun fits(extra: List<String>) = Tokens.of((parts + extra).joinToString(" ")) <= budget.summary

    private fun add(part: String?) {
        val text = part?.takeIf { it.isNotBlank() } ?: return
        if (fits(listOf(text))) parts += text
    }

    fun of(title: String?, older: List<Int>): String? {
        add(title?.let { "Topic: ${it.trimEnd('.')}." })
        add(transcript.compaction?.let { "Earlier summary: ${clipHead(firstSentence(oneLine(it)), budget.compaction)}" })
        gists(older).forEach { parts += it }
        return parts.joinToString(" ").ifEmpty { null }
    }

    /** The highest-scoring older turns that fit, taken in rank order and each re-checked with those already taken, then in chat order. */
    private fun gists(older: List<Int>): List<String> {
        val ranked = older.map { it to gistScore(transcript.spans[it], budget) }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Int, Int>> { it.second }.thenByDescending { it.first }).map { it.first }
        val taken = mutableListOf<Int>()
        for (index in ranked) {
            if (fits((taken + index).sorted().map { gistOf(transcript.spans[it], budget) })) taken += index
        }
        return taken.sorted().map { gistOf(transcript.spans[it], budget) }
    }
}

private fun gistScore(span: TranscriptSpan, budget: ContextBudget): Int {
    val size = minOf(Tokens.of(span.text), budget.gistScoreCap)
    if (size < budget.minGist) return 0
    return when (span.role) {
        TranscriptRole.User -> size.count + if (span.text.contains('?') || span.text.contains('\uff1f')) QUESTION_BONUS else 0
        TranscriptRole.Assistant -> size.count / ASSISTANT_DIVISOR
    }
}

private const val QUESTION_BONUS = 8
private const val ASSISTANT_DIVISOR = 4

private fun gistOf(span: TranscriptSpan, budget: ContextBudget): String =
    "${span.role.label}: ${clipHead(telegraphic(oneLine(span.text)), budget.gist)}"

/** Drops English filler words so a gist spends its few tokens on content; negations stay, other languages are untouched. */
internal fun telegraphic(text: String): String =
    text.split(' ').filterNot { word -> word.trim(',', '.', ';', ':', '!', '?').lowercase() in FILLER }.joinToString(" ")

private val FILLER = setOf(
    "a", "an", "the", "to", "of", "is", "are", "was", "be", "we", "you", "i", "it", "that", "this", "can", "could", "would",
    "will", "should", "please", "and", "but", "so", "then", "do", "does", "have", "has", "my", "our", "your", "for", "on",
    "in", "at", "with", "as", "just", "need", "like", "also", "me", "us", "let's", "lets", "ok", "okay", "yes", "hi", "hello",
)

/** One plain line: no line breaks and no markdown emphasis, which costs tokens in a pinned prompt and means nothing aloud. */
internal fun oneLine(text: String): String = text.trim().replace(emphasis, "").replace(Regex("\\s+"), " ")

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

internal fun clipTokens(text: String, max: Tokens): String = Clip.Middle.fit(text, max)

internal fun clipHead(text: String, max: Tokens): String = Clip.End.fit(text, max)

private fun boundedLine(span: TranscriptSpan, max: Tokens, budget: ContextBudget): String? {
    val full = span.render()
    if (Tokens.of(full) <= max) return full
    val prefix = "${span.role.label}: "
    val room = max - Tokens.of(prefix) - Tokens(1)
    val body = listDigest(span.text, room, budget) ?: clipTokens(oneLine(span.text), room)
    return if (body.isEmpty()) null else prefix + body
}

private val listItem = Regex("^\\s*(?:\\d{1,2}[.):]|[-*\u2022])\\s+(.+)$")

/**
 * A long answer that lists alternatives keeps the lead-in and every item, each cut short, because "the second one"
 * needs all of them; null when the text is not a list or even the shortened list does not fit.
 */
private fun listDigest(text: String, max: Tokens, budget: ContextBudget): String? {
    val lines = text.trim().lines()
    val items = lines.mapNotNull { listItem.matchEntire(it)?.groupValues?.get(1) }
    if (items.size < 2) return null
    val lead = lines.take(lines.indexOfFirst { listItem.matches(it) }).joinToString(" ").let(::oneLine)
    for (perItem in generateSequence(budget.item) { it - Tokens(2) }.takeWhile { it >= budget.minItem }) {
        val numbered = items.mapIndexed { index, item -> "${index + 1}) ${clipHead(oneLine(item), perItem)}" }
        val head = clipHead(lead, minOf(perItem, budget.lead)).takeIf { it.isNotEmpty() }
        val digest = (listOfNotNull(head) + numbered).joinToString("; ")
        if (Tokens.of(digest) <= max) return digest
    }
    return null
}
