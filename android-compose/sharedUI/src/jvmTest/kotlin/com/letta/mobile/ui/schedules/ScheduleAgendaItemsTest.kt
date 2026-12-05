package com.letta.mobile.ui.schedules

import com.letta.mobile.data.schedules.CalendarDay
import com.letta.mobile.data.schedules.CalendarEvent
import com.letta.mobile.data.schedules.RunStatus
import com.letta.mobile.data.schedules.ScheduleRun
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The agenda's lines: headings, the now line between past and future today, folded empty days. */
class ScheduleAgendaItemsTest {
    private val today = LocalDate(2026, 10, 28)
    private val tomorrow = LocalDate(2026, 10, 29)

    private fun event(id: String, minute: Int) =
        CalendarEvent(ScheduleRun(id, id, Instant.parse("2026-10-28T00:00:00Z"), RunStatus.Upcoming), minute)

    @Test
    fun theNowLineSitsBetweenWhatRanAndWhatIsComing() {
        val days = listOf(
            CalendarDay(today, listOf(event("early", 540), event("late", 900)), emptyList()),
            CalendarDay(tomorrow, emptyList(), emptyList()),
        )
        val items = agendaItems(days, today, nowMinute = 620)
        val kinds = items.map {
            when (it) {
                is AgendaItem.Heading -> "heading"
                is AgendaItem.Empty -> "empty"
                is AgendaItem.Now -> "now"
                is AgendaItem.Entry -> "entry"
            }
        }
        assertEquals(listOf("heading", "entry", "now", "entry", "empty"), kinds)
    }

    @Test
    fun consecutiveEmptyDaysFoldIntoOneLineAndDaysWithRunsKeepTheirHeadings() {
        val friday = LocalDate(2026, 10, 30)
        val saturday = LocalDate(2026, 10, 31)
        val sunday = LocalDate(2026, 11, 1)
        val monday = LocalDate(2026, 11, 2)
        val days = listOf(
            CalendarDay(friday, listOf(event("standup", 540)), emptyList()),
            CalendarDay(saturday, emptyList(), emptyList()),
            CalendarDay(sunday, emptyList(), emptyList()),
            CalendarDay(monday, listOf(event("standup", 540)), emptyList()),
        )
        val items = agendaItems(days, today, nowMinute = 620)
        assertEquals(listOf(friday, monday), items.filterIsInstance<AgendaItem.Heading>().map { it.date })
        assertEquals(listOf(AgendaItem.Empty(saturday, sunday)), items.filterIsInstance<AgendaItem.Empty>())
        assertTrue(items.indexOfFirst { it is AgendaItem.Empty } < items.indexOfFirst { it is AgendaItem.Heading && it.date == monday })
        assertEquals("Sat 31 – Sun 1 · nothing scheduled", ScheduleRunText.emptyDays(saturday, sunday))
        assertEquals("Sat 31 · nothing scheduled", ScheduleRunText.emptyDays(saturday, saturday))
    }

    @Test
    fun emptyDaysSplitByADayWithRunsStayTwoLines() {
        val days = listOf(
            CalendarDay(LocalDate(2026, 10, 31), emptyList(), emptyList()),
            CalendarDay(LocalDate(2026, 11, 1), listOf(event("sweep", 150)), emptyList()),
            CalendarDay(LocalDate(2026, 11, 2), emptyList(), emptyList()),
        )
        val empties = agendaItems(days, today, nowMinute = 0).filterIsInstance<AgendaItem.Empty>()
        assertEquals(2, empties.size)
        assertTrue(empties.all { it.from == it.to })
    }

    @Test
    fun afterTheLastRunTheNowLineEndsTheDay() {
        val items = agendaItems(listOf(CalendarDay(today, listOf(event("early", 540)), emptyList())), today, nowMinute = 1200)
        assertTrue(items.last() is AgendaItem.Now)
        assertEquals(1, items.count { it is AgendaItem.Now })
    }

    @Test
    fun runTextIsHonestAboutUnknownOutcomes() {
        assertEquals("No run record", ScheduleRunText.outcome(RunStatus.Unrecorded))
        assertEquals("9:05", ScheduleRunText.shortTime(Instant.parse("2026-10-28T09:05:00Z"), kotlinx.datetime.TimeZone.UTC))
        assertEquals("12:30", ScheduleRunText.shortTime(Instant.parse("2026-10-28T12:30:00Z"), kotlinx.datetime.TimeZone.UTC))
        assertEquals("Tomorrow", ScheduleRunText.dayHeading(tomorrow, today))
        assertEquals("Friday, Oct 30", ScheduleRunText.dayHeading(LocalDate(2026, 10, 30), today))
    }
}
