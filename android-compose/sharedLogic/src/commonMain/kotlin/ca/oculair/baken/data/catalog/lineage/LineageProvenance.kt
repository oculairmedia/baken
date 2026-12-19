package ca.oculair.baken.data.catalog.lineage

import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format
import kotlinx.datetime.format.MonthNames
import kotlinx.datetime.format.Padding
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime

/**
 * The words a session tree shows for a divergence-as-fork (catalog-v1 §3.4): which node wrote the
 * stranded line and when the catalog recorded it, one quiet line every host draws alike.
 */
object LineageProvenance {
    /** "Diverged on Laptop at 8:07 PM" (today) or "… at Dec 18, 8:07 PM", in [zone]. */
    fun line(divergence: LineageDivergence, now: Instant, zone: TimeZone): String =
        "Diverged on ${writer(divergence)} at ${time(Instant.fromEpochMilliseconds(divergence.detectedAtMs), now, zone)}"

    /** The node that wrote the stranded line: its member name, else "device" and the start of its id. */
    fun writer(divergence: LineageDivergence): String =
        divergence.strandedHolderName ?: "device ${divergence.strandedHolder.take(SHORT_NODE_ID)}"

    /** The title of a stranded line the host does not list yet, after the conversation it split from. */
    fun branchTitle(parentTitle: String, divergence: LineageDivergence): String = "$parentTitle (${writer(divergence)})"

    /** The row menu's way from one line of a divergence to the other. */
    fun openOther(divergence: LineageDivergence, fromBranch: Boolean): String =
        if (fromBranch) OPEN_CONTINUED else "Open line from ${writer(divergence)}"

    private fun time(at: Instant, now: Instant, zone: TimeZone): String {
        val local = at.toLocalDateTime(zone)
        return if (local.date == now.toLocalDateTime(zone).date) local.format(Clock) else local.format(DayAndClock)
    }

    /** The continued line's entry on a stranded line's menu. */
    const val OPEN_CONTINUED: String = "Open continued line"

    private const val SHORT_NODE_ID = 8

    private val Clock = LocalDateTime.Format {
        amPmHour(Padding.NONE)
        char(':')
        minute()
        char(' ')
        amPmMarker("AM", "PM")
    }

    private val DayAndClock = LocalDateTime.Format {
        monthName(MonthNames.ENGLISH_ABBREVIATED)
        char(' ')
        day(Padding.NONE)
        chars(", ")
        amPmHour(Padding.NONE)
        char(':')
        minute()
        char(' ')
        amPmMarker("AM", "PM")
    }
}

/** One divergence as its two lines: [continuedId] went on where it was, [branchId] holds the stranded line. */
data class DivergenceBranch(val continuedId: String, val branchId: String, val divergence: LineageDivergence)

/** Every divergence among these parents (by conversation id, as [ConversationParent]s), ordered by branch. */
fun Map<String, ConversationParent>.divergenceBranches(): List<DivergenceBranch> =
    mapNotNull { (id, parent) -> parent.divergence?.let { DivergenceBranch(parent.conversationId, id, it) } }
        .sortedBy(DivergenceBranch::branchId)
