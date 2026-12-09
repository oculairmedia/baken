package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.firstSentence
import com.letta.mobile.data.model.MessageId

/** Token budgets (see [estimateTokens]) for the chat handoff in a live call's pinned system prompt. */
internal const val EVIDENCE_TOKENS = 100
internal const val SUMMARY_TOKENS = 100
internal const val HANDOFF_TOKENS = 200
private const val SPAN_TOKENS = 56
private const val ITEM_TOKENS = 14
private const val MIN_ITEM_TOKENS = 4
private const val LEAD_TOKENS = 6
private const val PINNED_TOKENS = 50
private const val NEWEST_ALWAYS = 4
private const val TRIVIAL_TOKENS = 5
private const val MIN_SPAN_TOKENS = 10
private const val GIST_TOKENS = 44
private const val MIN_GIST_TOKENS = 12
private const val COMPACTION_TOKENS = 28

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
 * turns [evidence] verbatim. Either may be absent; together they never exceed [HANDOFF_TOKENS].
 */
internal data class LiveHandoff(val summary: String?, val evidence: String?) {
    val tokens: Int get() = listOfNotNull(summary, evidence).sumOf(::estimateTokens)
    val isEmpty: Boolean get() = summary == null && evidence == null
}

/**
 * Summary-first handoff: the newest turns verbatim (newest-first fill, turns the model judged essential kept even when
 * old), and a bounded deterministic summary of everything that did not fit: the conversation title, the compaction
 * summary, and the gists of the most informative older turns. Nothing here calls a model.
 */
internal fun composeHandoff(transcript: LiveTranscript, title: String?, pinned: Set<Int> = emptySet()): LiveHandoff {
    val spans = transcript.spans
    val chosen = sortedSetOf<Int>()
    val lines = HashMap<Int, String>()
    fun joined(extra: Int? = null) = (chosen + listOfNotNull(extra)).sorted().joinToString("\n") { lines.getValue(it) }
    fun take(index: Int, cap: Int): Boolean {
        val room = minOf(cap, EVIDENCE_TOKENS - estimateTokens(joined()) - 1)
        if (room < MIN_SPAN_TOKENS) return false
        lines[index] = boundedLine(spans[index], room) ?: return false
        // The estimate is not additive (it rounds up over the whole text), so the joined text is what is held to budget.
        if (estimateTokens(joined(index)) > EVIDENCE_TOKENS) { lines.remove(index); return false }
        chosen += index
        return true
    }
    var pinnedUsed = 0
    for (index in pinned.sortedDescending()) {
        val cost = estimateTokens(boundedLine(spans[index], SPAN_TOKENS).orEmpty()) + 1
        if (pinnedUsed + cost <= PINNED_TOKENS && take(index, SPAN_TOKENS)) pinnedUsed += cost
    }
    val candidates = spans.indices.reversed().filter { index ->
        index !in chosen && (spans.size - index <= NEWEST_ALWAYS || estimateTokens(spans[index].text) >= TRIVIAL_TOKENS)
    }
    // Newest first, and the first turn that no longer fits ends the fill: older ones would only leave gaps.
    candidates.takeWhile { take(it, SPAN_TOKENS) }
    val evidence = joined().ifEmpty { null }
    val older = spans.indices.filter { it !in chosen }
    return LiveHandoff(summaryOf(transcript, title, older), evidence)
}

private fun summaryOf(transcript: LiveTranscript, title: String?, older: List<Int>): String? {
    val parts = mutableListOf<String>()
    // The estimate rounds up over a whole text, so the joined summary, not the sum of its parts, is held to budget.
    fun add(part: String?): Boolean {
        val text = part?.takeIf { it.isNotBlank() } ?: return false
        if (estimateTokens((parts + text).joinToString(" ")) > SUMMARY_TOKENS) return false
        parts += text
        return true
    }
    add(title?.let { "Topic: ${it.trimEnd('.')}." })
    add(transcript.compaction?.let { "Earlier summary: ${clipHead(firstSentence(oneLine(it)), COMPACTION_TOKENS)}" })
    val ranked = older.map { it to gistScore(transcript.spans[it]) }.filter { it.second > 0 }
        .sortedWith(compareByDescending<Pair<Int, Int>> { it.second }.thenByDescending { it.first })
    val picked = ranked.map { it.first }.filter { index ->
        estimateTokens((parts + gistOf(transcript.spans[index])).joinToString(" ")) <= SUMMARY_TOKENS
    }
    // Greedy by rank, then in chat order: re-check each against the budget with the ones already taken.
    val taken = mutableListOf<Int>()
    for (index in picked) {
        val chosen = (taken + index).sorted().map { gistOf(transcript.spans[it]) }
        if (estimateTokens((parts + chosen).joinToString(" ")) <= SUMMARY_TOKENS) taken += index
    }
    taken.sorted().forEach { parts += gistOf(transcript.spans[it]) }
    return parts.joinToString(" ").ifEmpty { null }
}

private fun gistScore(span: TranscriptSpan): Int {
    val size = minOf(estimateTokens(span.text), 40)
    if (size < MIN_GIST_TOKENS) return 0
    return when (span.role) {
        TranscriptRole.User -> size + if (span.text.contains('?') || span.text.contains('\uff1f')) 8 else 0
        TranscriptRole.Assistant -> size / 4
    }
}

private fun gistOf(span: TranscriptSpan): String {
    val label = "${span.role.label}:"
    return "$label ${clipHead(telegraphic(oneLine(span.text)), GIST_TOKENS)}"
}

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

/** [text] cut from the middle with `...` so it fits [maxTokens]; unchanged when it already does. */
internal fun clipTokens(text: String, maxTokens: Int): String {
    if (estimateTokens(text) <= maxTokens) return text
    val points = text.codePoints().toArray()
    var best = 0
    var low = 1
    var high = points.size
    while (low <= high) {
        val count = (low + high) / 2
        if (estimateTokens(middleCut(points, count)) <= maxTokens) { best = count; low = count + 1 } else high = count - 1
    }
    return if (best == 0) "" else middleCut(points, best)
}

/** [text] cut at the end with `...` so it fits [maxTokens]: a gist reads from its start, where the subject is. */
internal fun clipHead(text: String, maxTokens: Int): String {
    if (estimateTokens(text) <= maxTokens) return text
    val points = text.codePoints().toArray()
    var best = 0
    var low = 1
    var high = points.size
    while (low <= high) {
        val count = (low + high) / 2
        if (estimateTokens(String(points, 0, count).trimEnd() + "...") <= maxTokens) { best = count; low = count + 1 } else high = count - 1
    }
    return if (best == 0) "" else String(points, 0, best).trimEnd() + "..."
}

private fun middleCut(points: IntArray, count: Int): String {
    val head = (count + 1) / 2
    val tail = count / 2
    return String(points, 0, head) + "..." + String(points, points.size - tail, tail)
}

private fun boundedLine(span: TranscriptSpan, maxTokens: Int): String? {
    val full = span.render()
    if (estimateTokens(full) <= maxTokens) return full
    val prefix = "${span.role.label}: "
    val room = maxTokens - estimateTokens(prefix) - 1
    val body = listDigest(span.text, room) ?: clipTokens(oneLine(span.text), room)
    return if (body.isEmpty()) null else prefix + body
}

private val listItem = Regex("^\\s*(?:\\d{1,2}[.):]|[-*\u2022])\\s+(.+)$")

/**
 * A long answer that lists alternatives keeps the lead-in and every item, each cut short, because "the second one"
 * needs all of them; null when the text is not a list or even the shortened list does not fit.
 */
private fun listDigest(text: String, maxTokens: Int): String? {
    val lines = text.trim().lines()
    val items = lines.mapNotNull { listItem.matchEntire(it)?.groupValues?.get(1) }
    if (items.size < 2) return null
    val firstItem = lines.indexOfFirst { listItem.matches(it) }
    val lead = lines.take(firstItem).joinToString(" ").let(::oneLine)
    for (perItem in ITEM_TOKENS downTo MIN_ITEM_TOKENS step 2) {
        val numbered = items.mapIndexed { index, item -> "${index + 1}) ${clipHead(oneLine(item), perItem)}" }
        val digest = (listOf(clipHead(lead, minOf(perItem, LEAD_TOKENS))).filter { it.isNotEmpty() } + numbered).joinToString("; ")
        if (estimateTokens(digest) <= maxTokens) return digest
    }
    return null
}
