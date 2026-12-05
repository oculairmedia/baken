package com.letta.mobile.ui.shell.pages.schedules

import androidx.compose.material3.minimumInteractiveComponentSize
import com.letta.mobile.ui.shell.tokens.ShellType
import com.letta.mobile.ui.components.foundation.LettaDivider
import com.letta.mobile.ui.components.foundation.LettaNextButton
import com.letta.mobile.ui.components.foundation.LettaPreviousButton
import com.letta.mobile.ui.components.LettaRefreshAction
import com.letta.mobile.ui.components.foundation.LettaMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import com.letta.mobile.data.schedules.SchedulesView
import com.letta.mobile.ui.components.foundation.LettaChipTab
import com.letta.mobile.ui.components.foundation.LettaChipTabRow
import com.letta.mobile.ui.components.foundation.LettaRowLabel
import com.letta.mobile.ui.components.foundation.LettaSwitch
import com.letta.mobile.ui.components.LettaPageHeader
import com.letta.mobile.ui.theme.LettaDimens

/** The calendar range in view: its label, paging, a way back to today, and the zone times read in. */
internal class SchedulesRange(
    val label: String,
    /** Moves the shown range by this many pages (weeks, months, agenda pages). */
    val onShift: (Int) -> Unit,
    val onToday: () -> Unit,
    val zone: String,
)

internal class SchedulesHeaderParams(
    val view: SchedulesView,
    val onView: (SchedulesView) -> Unit,
    val range: SchedulesRange,
    /** Null hides "New schedule". */
    val onNew: (() -> Unit)?,
    val options: SchedulesPageOptions,
    val refresh: SchedulesRefresh,
    val layout: SchedulesHeaderLayout,
    val filters: SchedulesFilterParams,
)

/**
 * How wide the header is drawn. [wide]: the page itself is wide, so the view tabs, the range and the
 * "All agents" switch share one row. [switcherInHeader]: the window is wide (the page may be
 * narrower beside the shell's panels), so the view tabs sit in the header rather than in
 * [SchedulesViewBar].
 */
internal class SchedulesHeaderLayout(val wide: Boolean, val switcherInHeader: Boolean)

/** Reloading the library: the header's refresh icon on pointer hosts, the body's pull on touch. */
internal class SchedulesRefresh(val refreshing: Boolean, val onRefresh: () -> Unit)

/**
 * The shared page header: the title with refresh and "New schedule" at its end; then the view tabs
 * (when the window is wide) and the navigator row (today, paging, the range) ending in the
 * "All agents" switch; on a phone the switch ends the filter row instead, beside the paused filter;
 * then the zone the times are in.
 */
@Composable
internal fun SchedulesHeader(params: SchedulesHeaderParams) {
    val hasRange = params.view.hasRange
    LettaPageHeader(
        title = "Schedules".takeIf { params.options.showTitle },
        primaryAction = params.onNew?.let { LettaMenuItem(label = "New schedule", onClick = it) },
        caption = "Times in ${params.range.zone}".takeIf { hasRange },
        // Touch pulls the body down instead (SchedulesMainContent's LettaRefreshable).
        refresh = { LettaRefreshAction(refreshing = params.refresh.refreshing, onRefresh = params.refresh.onRefresh) },
        controls = {
            val layout = params.layout
            when {
                layout.wide -> SchedulesWideControls(params)
                layout.switcherInHeader -> {
                    SchedulesViewTabs(params, Modifier.fillMaxWidth())
                    SchedulesNavigatorRow(params)
                }
                hasRange -> RangeNavigation(params.range, shown = true, compact = true, modifier = Modifier.fillMaxWidth())
            }
            SchedulesFilters(params.filters, withSwitch = !layout.switcherInHeader)
        },
    )
}

/** The view tabs, the range beside them, and the "All agents" switch at the row's end. */
@Composable
private fun SchedulesWideControls(params: SchedulesHeaderParams) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        SchedulesViewTabs(params, Modifier.weight(1f))
        RangeNavigation(params.range, params.view.hasRange, compact = false)
        AllAgentsSwitch(params.filters)
    }
}

/** A medium page's navigator under the tabs: the range takes the row, the "All agents" switch ends it. */
@Composable
private fun SchedulesNavigatorRow(params: SchedulesHeaderParams) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        RangeNavigation(params.range, params.view.hasRange, compact = true, modifier = Modifier.weight(1f))
        AllAgentsSwitch(params.filters)
    }
}

/** Every view as a chip tab, for a header that carries the switcher. */
@Composable
private fun SchedulesViewTabs(params: SchedulesHeaderParams, modifier: Modifier) {
    LettaChipTabRow(modifier.testTag(SchedulesPageTags.VIEW_TABS)) {
        SchedulesView.entries.forEach { entry ->
            LettaChipTab(
                text = entry.label,
                active = entry == params.view,
                onClick = { params.onView(entry) },
                modifier = Modifier.testTag(SchedulesPageTags.tab(entry)),
            )
        }
    }
}

/**
 * Today / previous / range / next. On views without a range it stays in the layout (invisible) so
 * nothing beside it shifts; a [compact] label takes the row's middle.
 */
@Composable
private fun RangeNavigation(range: SchedulesRange, shown: Boolean, compact: Boolean, modifier: Modifier = Modifier) {
    val onToday = if (shown) range.onToday else NO_OP
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.alpha(if (shown) 1f else 0f),
    ) {
        LettaChipTab(
            text = "Today",
            active = false,
            onClick = onToday,
            modifier = Modifier.testTag(SchedulesPageTags.TODAY),
        )
        LettaPreviousButton(
            onClick = { range.onShift(-1) },
            contentDescription = "Previous",
            modifier = Modifier.testTag(SchedulesPageTags.PREVIOUS_WEEK),
            enabled = shown,
        )
        Text(
            range.label,
            style = if (compact) MaterialTheme.typography.titleSmall else ShellType.bodyEmphasis,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = rangeLabelModifier(compact).testTag(SchedulesPageTags.RANGE),
        )
        LettaNextButton(
            onClick = { range.onShift(1) },
            contentDescription = "Next",
            modifier = Modifier.testTag(SchedulesPageTags.NEXT_WEEK),
            enabled = shown,
        )
    }
}

private val NO_OP: () -> Unit = {}

/** A compact range label takes the row's middle; beside the tabs it is as wide as its text. */
private fun RowScope.rangeLabelModifier(compact: Boolean): Modifier {
    if (!compact) return Modifier
    return Modifier.weight(1f)
}

/** What the filter row shows: the "All agents" switch's state, and the paused toggle when any schedule is paused. */
internal class SchedulesFilterParams(
    val state: SchedulesPageState,
    val onAllAgents: (Boolean) -> Unit,
    /** Null hides the toggle (nothing is paused). */
    val showPaused: Boolean?,
    val onTogglePaused: () -> Unit,
)

/** Whether paused schedules show; on a phone ([withSwitch]) the "All agents" switch ends the row. */
@Composable
private fun SchedulesFilters(params: SchedulesFilterParams, withSwitch: Boolean) {
    if (!withSwitch && params.showPaused == null) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        LettaChipTabRow(Modifier.weight(1f)) {
            params.showPaused?.let { shown -> SchedulesPausedChip(shown, params.onTogglePaused) }
        }
        if (withSwitch) AllAgentsSwitch(params)
    }
}

/**
 * The page's one agent scope control: off lists the focused agent's schedules, on widens to every
 * agent's. With no agent focused it is on and cannot be turned off.
 */
@Composable
private fun AllAgentsSwitch(params: SchedulesFilterParams) {
    val state = params.state
    LettaSwitch(
        label = LettaRowLabel(ALL_AGENTS_LABEL, enabled = state.canToggleAllAgents),
        checked = state.showsEveryAgent,
        onCheckedChange = params.onAllAgents,
        modifier = Modifier.testTag(SchedulesPageTags.ALL_AGENTS),
    )
}

private const val ALL_AGENTS_LABEL = "All agents"

@Composable
private fun SchedulesPausedChip(shown: Boolean, onToggle: () -> Unit) {
    val text = if (shown) "Paused: shown" else "Paused: hidden"
    LettaChipTab(text = text, active = shown, onClick = onToggle, modifier = Modifier.testTag(SchedulesPageTags.PAUSED_FILTER))
}

/** A phone's view switcher: every view as an equal, finger-sized segment along the bottom edge. */
@Composable
internal fun SchedulesViewBar(view: SchedulesView, onView: (SchedulesView) -> Unit) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).testTag(SchedulesPageTags.VIEW_BAR)) {
        LettaDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = LettaDimens.Space.xs)) {
            SchedulesView.entries.forEach { entry ->
                // The chip is the segment's one click target; the box only centres it in its share.
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    LettaChipTab(
                        text = entry.label,
                        active = entry == view,
                        onClick = { onView(entry) },
                        modifier = Modifier.minimumInteractiveComponentSize().testTag(SchedulesPageTags.tab(entry)),
                    )
                }
            }
        }
    }
}
