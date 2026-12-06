package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.live.port.LiveVoiceCommand
import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.port.LiveVoiceItemProgress
import com.letta.mobile.data.voice.live.port.LiveVoiceSampleRange

/** The output of one item's audio that a barge-in or flush leaves unplayed: where to cut it. */
internal data class LedgerCut(
    /** The item to truncate. */
    val item: LiveVoiceItemId,
    /** Samples of this item (not of the stream) that were actually rendered. */
    val position: SamplePosition,
)

/** What interrupting playback resolves: every accepted sample is now either played or dropped. */
internal data class LedgerInterruption(
    /** Rendered output the host has not yet been told about. */
    val played: List<LiveVoiceSampleRange>,
    /** Accepted output that was never rendered. */
    val dropped: List<LiveVoiceSampleRange>,
    /** Where each affected item is cut, in output order. */
    val cuts: List<LedgerCut>,
)

/**
 * The honest books of one call's output audio, in samples per channel; pure arithmetic with no clock.
 *
 * The host numbers every sample it sends in one *output stream* position space. The client may receive
 * a sample and play it ([accept]) or refuse it on arrival ([skip], for an item already truncated or a
 * range the host flushed); both advance [streamEnd], so ranges reported back always speak the host's
 * positions. Accepted samples are also counted without gaps; the player only knows how many it has
 * rendered since it opened, and reports that through [render].
 *
 * Laws, for any sequence of operations: [rendered] never decreases and never exceeds what was accepted
 * and not dropped; a sample is reported played at most once, and never reported dropped after being
 * played; an [interrupt] resolves every accepted sample into exactly one of played or dropped; a cut
 * position is item-relative (the end of the item's last rendered sample) and never exceeds the
 * samples of that item received.
 */
internal class PlaybackLedger {
    private class Run(
        val item: LiveVoiceItemId,
        val start: Long,
        var length: Long,
        val acceptedBefore: Long,
        val itemBefore: Long,
    ) {
        val acceptedEnd: Long get() = acceptedBefore + length

        /** Whether [item]'s audio at stream position [at] extends this run: same item, and no skipped samples between. */
        fun continuedBy(item: LiveVoiceItemId, at: Long): Boolean = this.item == item && start + length == at
    }

    /** Where a stretch of the output stream sits in its item's own audio, received samples (accepted or skipped) only. */
    private class Segment(val item: LiveVoiceItemId, val start: Long, var length: Long, val itemStart: Long) {
        /** Whether [item]'s samples starting at stream position [at] extend this segment. */
        fun continuedBy(item: LiveVoiceItemId, at: Long): Boolean = this.item == item && start + length == at
    }

    // Runs not yet fully resolved (reported played or dropped), in output order.
    private val runs = ArrayList<Run>()

    // Every stretch of the stream received so far, so a report can name items and item samples; one per item and gap.
    private val segments = ArrayList<Segment>()

    // Per item: how much of it the host has been told was played, in the item's own samples.
    private val itemReportedPlayed = HashMap<LiveVoiceItemId, Long>()
    private val itemTotals = HashMap<LiveVoiceItemId, Long>()

    // Per item: how far into its own audio the device has rendered (the end of its last rendered sample).
    private val itemPlayedEnd = HashMap<LiveVoiceItemId, Long>()

    // Index in accepted space below which everything is resolved and reported.
    private var resolved = 0L
    private var reportedPlayed = 0L
    private var epochBase = 0L

    /** The output stream position after the last sample received, accepted or skipped. */
    var streamEnd: Long = 0L
        private set

    /** Samples accepted for playback so far. */
    var accepted: Long = 0L
        private set

    /** Accepted samples the device has actually rendered; never decreasing. */
    var rendered: Long = 0L
        private set

    /** Accepted samples that were dropped unrendered. */
    var dropped: Long = 0L
        private set

    /** Rendered samples the host has not been told about yet. */
    val unreported: Long get() = rendered - reportedPlayed

    /** Accepted samples neither rendered nor dropped. */
    val unrendered: Long get() = accepted - dropped - rendered

    /** Accepts [count] decoded samples of [item] for playback; returns the stream range they occupy. */
    fun accept(item: LiveVoiceItemId, count: Int): LiveVoiceSampleRange {
        require(count > 0) { "An empty delta has no range" }
        val start = streamEnd
        val last = runs.lastOrNull()?.takeIf { it.continuedBy(item, start) }
        val before = itemTotals[item] ?: 0L
        if (last != null) {
            last.length += count
        } else {
            runs += Run(item, start, count.toLong(), accepted, before)
        }
        itemTotals[item] = before + count
        accepted += count
        received(item, start, count, before)
        return range(start, start + count)
    }

    /**
     * Refuses [count] decoded samples of [item] on arrival; returns the stream range that is therefore
     * dropped. They still occupy the item's own timeline, so a later cut of it stays in the host's terms.
     */
    fun skip(item: LiveVoiceItemId, count: Int): LiveVoiceSampleRange {
        require(count > 0) { "An empty delta has no range" }
        val start = streamEnd
        val before = itemTotals[item] ?: 0L
        itemTotals[item] = before + count
        received(item, start, count, before)
        return range(start, start + count)
    }

    private fun received(item: LiveVoiceItemId, start: Long, count: Int, itemStart: Long) {
        val last = segments.lastOrNull()
        if (last?.continuedBy(item, start) == true) {
            last.length += count
        } else {
            segments += Segment(item, start, count.toLong(), itemStart)
        }
        streamEnd += count
    }

    /**
     * The playback report of [played] and [dropped] stream ranges: as they are, and per item in the item's own samples
     * with what was played of it in all, so an item cut before any of it played is reported at zero played and never as
     * heard. Each item's played total never decreases.
     */
    fun report(played: List<LiveVoiceSampleRange>, dropped: List<LiveVoiceSampleRange>): LiveVoiceCommand.Playback {
        val touched = LinkedHashMap<LiveVoiceItemId, MutableList<LiveVoiceSampleRange>>()
        for (r in played) {
            inItems(r) { item, _, end ->
                itemReportedPlayed[item] = maxOf(itemReportedPlayed[item] ?: 0L, end)
                touched.getOrPut(item) { ArrayList() }
            }
        }
        for (r in dropped) inItems(r) { item, from, to -> touched.getOrPut(item) { ArrayList() }.addMerged(from, to) }
        val buffered = SamplePosition(unrendered)
        val progress = touched.map { (item, drops) ->
            LiveVoiceItemProgress(item, SamplePosition(itemReportedPlayed[item] ?: 0L), drops, buffered)
        }
        return LiveVoiceCommand.Playback(played, dropped, progress)
    }

    /** Calls [action] with each item part of stream range [r]: the item and the part's bounds in its own samples. */
    private inline fun inItems(r: LiveVoiceSampleRange, action: (LiveVoiceItemId, Long, Long) -> Unit) {
        for (segment in segments) {
            val lo = maxOf(r.start.value, segment.start)
            val hi = minOf(r.end.value, segment.start + segment.length)
            if (hi > lo) action(segment.item, segment.itemStart + (lo - segment.start), segment.itemStart + (hi - segment.start))
        }
    }

    /**
     * Records that the current player has rendered [total] samples since it opened (each [interrupt]
     * ends one player; a new one counts from zero again). Capped at what is unresolved, never backwards.
     */
    fun render(total: Long) {
        rendered = maxOf(rendered, minOf(epochBase + total, accepted - dropped))
    }

    /** Takes the rendered samples not yet reported, as stream ranges; each sample is reported once. */
    fun takePlayed(): List<LiveVoiceSampleRange> {
        val count = rendered - reportedPlayed
        val ranges = extents(resolved, resolved + count)
        for (run in runs) {
            val hi = minOf(resolved + count, run.acceptedEnd)
            if (hi > maxOf(resolved, run.acceptedBefore)) {
                itemPlayedEnd[run.item] = maxOf(itemPlayedEnd[run.item] ?: 0L, run.itemBefore + (hi - run.acceptedBefore))
            }
        }
        resolved += count
        reportedPlayed = rendered
        runs.removeAll { it.acceptedEnd <= resolved }
        return ranges
    }

    /**
     * Stops here: whatever was rendered is reported, whatever was not is dropped, and each item with
     * unrendered audio is cut at its rendered length. [current] is the item of a response still being
     * produced, which is cut too even when everything it has sent so far was played.
     */
    fun interrupt(current: LiveVoiceItemId? = null): LedgerInterruption {
        val played = takePlayed()
        val lost = extents(resolved, accepted)
        val cuts = LinkedHashMap<LiveVoiceItemId, Long>()
        for (run in runs) cuts.getOrPut(run.item) { itemPlayedEnd[run.item] ?: 0L }
        if (current != null && itemTotals.containsKey(current)) cuts.getOrPut(current) { itemPlayedEnd[current] ?: 0L }
        dropped += accepted - resolved
        runs.clear()
        resolved = accepted
        epochBase = rendered
        return LedgerInterruption(played, lost, cuts.map { (item, position) -> LedgerCut(item, SamplePosition(position)) })
    }

    /** The stream ranges of accepted samples with index in `[from, to)`, adjacent ranges merged. */
    private fun extents(from: Long, to: Long): List<LiveVoiceSampleRange> {
        val out = ArrayList<LiveVoiceSampleRange>()
        for (run in runs) {
            val lo = maxOf(from, run.acceptedBefore)
            val hi = minOf(to, run.acceptedEnd)
            if (hi <= lo) continue
            val start = run.start + (lo - run.acceptedBefore)
            val end = run.start + (hi - run.acceptedBefore)
            val previous = out.lastOrNull()
            if (previous != null && previous.end.value == start) {
                out[out.lastIndex] = range(previous.start.value, end)
            } else {
                out += range(start, end)
            }
        }
        return out
    }
}

private fun MutableList<LiveVoiceSampleRange>.addMerged(from: Long, to: Long) {
    val previous = lastOrNull()
    if (previous != null && previous.end.value == from) this[lastIndex] = range(previous.start.value, to) else add(range(from, to))
}

internal fun range(start: Long, end: Long): LiveVoiceSampleRange =
    LiveVoiceSampleRange(SamplePosition(start), SamplePosition(end))
