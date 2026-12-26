package ca.oculair.baken.ui.schedules

import ca.oculair.baken.data.schedules.CalendarDay
import ca.oculair.baken.data.schedules.CalendarEntry
import kotlinx.datetime.LocalDate

/** One line of the agenda: a day heading, a stretch of empty days, a run or band, or the now line. */
internal sealed interface AgendaItem {
    val key: String

    data class Heading(val date: LocalDate, val count: Int) : AgendaItem {
        override val key: String get() = "h:$date"
    }

    /** Consecutive days [from] to [to] (one day when equal) with nothing on them, folded into one quiet line. */
    data class Empty(val from: LocalDate, val to: LocalDate = from) : AgendaItem {
        override val key: String get() = "e:$from"
    }

    data class Entry(val date: LocalDate, val entry: CalendarEntry) : AgendaItem {
        override val key: String
            get() = when (entry) {
                is CalendarEntry.Event -> "r:${entry.event.run.scheduleId}:${entry.event.run.instant}:${entry.event.run.recordId.orEmpty()}"
                is CalendarEntry.Band -> "b:$date:${entry.band.scheduleId}"
                is CalendarEntry.LeaseEntry -> "l:$date:${entry.span.lease.id}"
            }
    }

    data class Now(val minuteOfDay: Int) : AgendaItem {
        override val key: String get() = "now"
    }
}

/** Test tag of the agenda's quiet line that stands for a stretch of empty days. */
internal const val SCHEDULE_AGENDA_EMPTY_DAYS_TAG = "schedule_agenda_empty_days"

/**
 * The agenda's lines for [days]: each day with something on it gets its heading then its entries in
 * time order, with a now line on [today] between what has happened and what is coming. Consecutive
 * days with nothing on them get no heading: they fold into one [AgendaItem.Empty] line.
 */
internal fun agendaItems(days: List<CalendarDay>, today: LocalDate, nowMinute: Int): List<AgendaItem> = buildList {
    var emptyFrom: LocalDate? = null
    var emptyTo: LocalDate? = null
    fun closeEmpty() {
        val from = emptyFrom ?: return
        add(AgendaItem.Empty(from, emptyTo ?: from))
        emptyFrom = null
        emptyTo = null
    }
    days.forEach { day ->
        val entries = day.entries
        if (entries.isEmpty()) {
            if (emptyFrom == null) emptyFrom = day.date
            emptyTo = day.date
            return@forEach
        }
        closeEmpty()
        add(AgendaItem.Heading(day.date, day.runCount))
        addEntries(day.date, entries, placeNow = day.date == today, nowMinute = nowMinute)
    }
    closeEmpty()
}

/** A day's entries in time order, the now line before the first one still to come (or after the last). */
private fun MutableList<AgendaItem>.addEntries(date: LocalDate, entries: List<CalendarEntry>, placeNow: Boolean, nowMinute: Int) {
    var nowPlaced = !placeNow
    entries.forEach { entry ->
        if (!nowPlaced && entry.minuteOfDay > nowMinute) {
            add(AgendaItem.Now(nowMinute))
            nowPlaced = true
        }
        add(AgendaItem.Entry(date, entry))
    }
    if (!nowPlaced) add(AgendaItem.Now(nowMinute))
}
