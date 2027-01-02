package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.output.SpokenSegment
import ca.oculair.baken.data.voice.speech.SentenceChunker
import kotlin.math.roundToInt

/** The reply's spoken pieces as one text: in order, trimmed, one space between them. */
internal fun spokenReply(segments: List<SpokenSegment>): String =
    segments.sortedBy { it.index }.joinToString(SEPARATOR) { it.text.value.trim() }

/**
 * How many characters of [spokenReply] have been spoken at [nowMs]. A finished piece counts whole; so
 * do the pieces before it. The piece playing counts in proportion to how far its audio has played
 * (characters stand in for words: no word timings exist), or whole when [interpolate] is false
 * (reduced motion: the light moves a piece at a time) or its audio's length is not known yet.
 */
internal fun spokenCharacters(segments: List<SpokenSegment>, nowMs: Long, interpolate: Boolean): Int {
    var spoken = 0
    segments.sortedBy { it.index }.forEachIndexed { position, segment ->
        val length = segment.text.value.trim().length + if (position > 0) SEPARATOR.length else 0
        if (segment.finishedAtMs != null) {
            spoken += length
            return@forEachIndexed
        }
        return spoken + (length * playedShare(segment, nowMs, interpolate)).roundToInt()
    }
    return spoken
}

/** How much of a playing [segment]'s audio has played: all of it when it is not interpolated. */
private fun playedShare(segment: SpokenSegment, nowMs: Long, interpolate: Boolean): Float {
    val duration = segment.audioDurationMs?.takeIf { it > 0 } ?: return 1f
    if (!interpolate) return 1f
    return ((nowMs - segment.startedAtMs).toFloat() / duration).coerceIn(0f, 1f)
}

/** [reply] as the speech path speaks it: chunked and cleaned as one whole reply, pieces joined as [spokenReply] joins them. */
internal fun speakableReply(reply: String): String {
    if (reply.isBlank()) return ""
    val chunker = SentenceChunker()
    val pieces = chunker.push(VoiceText(reply)) + chunker.flush()
    return pieces.map { it.value.trim() }.filter { it.isNotEmpty() }.joinToString(SEPARATOR)
}

private const val SEPARATOR = " "

/** Match all aliases of the playing row, not earlier messages of the same run. */
internal fun messagePieces(history: List<SpokenSegment>, id: String, aliases: Set<String>): List<SpokenSegment> {
    if (history.playingId() !in aliases + id) return emptyList()
    var previous: SpokenSegment? = null
    var accepted = false
    return history.filter { piece ->
        val direct = piece.messageId?.value
        val continues = piece.ownerTurn != null && piece.ownerTurn == previous?.ownerTurn
        accepted = if (direct != null) direct == id || direct in aliases else accepted && continues
        previous = piece
        accepted
    }
}

/** A longer duration estimate can slow the edge but never erase words already lit. */
internal class PlaybackEdge {
    private var first: SpokenSegment? = null
    private var high = 0

    fun read(pieces: List<SpokenSegment>, now: Long, animate: Boolean): Int {
        val head = pieces.first()
        if (first?.index != head.index || first?.startedAtMs != head.startedAtMs) high = 0
        first = head
        high = maxOf(high, spokenCharacters(pieces, now, animate))
        return high
    }
}

/** Never carry identity across a turn boundary, even if the words happen to match. */
internal fun List<SpokenSegment>.playingId(): String? {
    val current = lastOrNull() ?: return null
    current.messageId?.let { return it.value }
    val turn = current.ownerTurn ?: return null
    return asReversed().asSequence().takeWhile { it.ownerTurn == turn }.firstNotNullOfOrNull { it.messageId?.value }
}
