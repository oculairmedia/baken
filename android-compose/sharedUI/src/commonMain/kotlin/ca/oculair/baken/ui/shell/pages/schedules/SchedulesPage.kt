package ca.oculair.baken.ui.shell.pages.schedules

import ca.oculair.baken.ui.components.LETTA_PAGE_PRIMARY_ACTION_TAG
import ca.oculair.baken.ui.components.LETTA_PAGE_CAPTION_TAG
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.schedules.CronTask
import ca.oculair.baken.data.schedules.RunRecord
import ca.oculair.baken.data.schedules.ScheduleClock
import ca.oculair.baken.data.schedules.ScheduleCreateRequest
import ca.oculair.baken.data.schedules.ScheduleLibraryState
import ca.oculair.baken.data.schedules.SchedulesPageModel
import ca.oculair.baken.data.schedules.SchedulesView
import ca.oculair.baken.ui.components.list.RosterListTag
import ca.oculair.baken.ui.host.LettaPane
import ca.oculair.baken.ui.schedules.CalendarDimens
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlin.jvm.JvmInline
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * The Schedules page shared by desktop, Android and web.
 *
 * A calendar of every schedule the host knows (native schedule-admin schedules and cron tasks,
 * merged by [SchedulesPageModel.defs]): Agenda, Week and Month views of upcoming and past runs, a
 * List of every definition and the run History. Times read in the viewer's zone, which the header
 * names. In a window at or above [LettaDimens.Pane.wideBreakpoint] the view switcher sits in the
 * header; below it the switcher is a bar at the bottom, in thumb reach. A page that wide opens on
 * Week, a narrower one on Agenda. The page shows the focused agent's schedules; the "All agents"
 * switch at the end of the navigator row widens it to the fleet (a host with no agent starts there).
 * From [CalendarDimens.railDockBreakpoint] the rail docks beside the calendar; below it a schedule's
 * or a run's detail opens in a sheet. "New schedule" (or tapping an empty hour) opens the cron
 * builder on a [LettaPane]; deleting asks first.
 *
 * Hosts own the data: sharedLogic's ScheduleLibraryController (plus, on desktop, its cron panel).
 */
@Composable
internal fun SchedulesPage(
    state: SchedulesPageState,
    actions: SchedulesPageActions,
    modifier: Modifier = Modifier,
    options: SchedulesPageOptions = SchedulesPageOptions(),
) {
    val clock = options.fixedClock ?: rememberTickingClock()
    val ui = rememberSchedulesPageUi(clock, options.initialView)
    val data = rememberSchedulesData(state, clock)
    SchedulesPageLayout(ui, SchedulesPageInput(state, actions, options, data), modifier)
    SchedulesPageDialogs(ui, state, actions, data)
}

/** Everything the page shows. [crons] are cron tasks the host loads beside the library's own. */
@Immutable
internal data class SchedulesPageState(
    val library: ScheduleLibraryState = ScheduleLibraryState(isLoading = false),
    val crons: List<CronTask> = emptyList(),
    /** The agent the host is focused on: the page loads and shows only its schedules. */
    val focusedAgentId: String? = null,
    /** False hides "New schedule" (no backend route, or no agent to schedule for). */
    val canCreate: Boolean = false,
    /**
     * True when the "All agents" switch widened a focused page to the fleet: [library] is then the
     * fleet's, and the page reads as if no agent were focused until the switch is turned off.
     */
    val allAgents: Boolean = false,
) {
    /** The agent the page is narrowed to: the focused one, unless the page was widened to every agent. */
    internal val pageFocus: String? get() = focusedAgentId.takeUnless { allAgents }

    /** The agent a new schedule is for: the page's focus, else the library's selection or fleet filter. */
    val targetAgentId: String? get() = pageFocus ?: library.scopeAgentId

    /** The agent whose schedules show: the page's focus, else the fleet's filter; null shows every agent's. */
    val scopeAgentId: String? get() = pageFocus ?: library.scopeAgentId

    /** Every agent's schedules show together, so each row names its agent and "New schedule" asks for one. */
    val showsFleet: Boolean get() = pageFocus == null && library.fleet

    /** The "All agents" switch is on: no single agent narrows the rows. */
    val showsEveryAgent: Boolean get() = scopeAgentId == null

    /** The switch can be turned off only where there is a focused agent to narrow back to. */
    val canToggleAllAgents: Boolean get() = !showsEveryAgent || focusedAgentId != null
}

/**
 * What the page asks its host to do. A null [onTogglePause] disables Pause / Resume.
 *
 * Deletes are typed by the list that rendered the row: [onDeleteCron] for a
 * cron task, [onDeleteSchedule] for a native schedule with the agent it belongs to, so a host never
 * has to guess the backend from a bare id.
 */
@Immutable
internal data class SchedulesPageActions(
    val onRefresh: () -> Unit = {},
    /** The "All agents" switch: true widens the page to every agent's schedules, false narrows it to the focused agent. */
    val onAllAgents: (Boolean) -> Unit = {},
    val onCreate: (ScheduleCreateRequest) -> Unit = {},
    val onDeleteSchedule: (NativeScheduleRef) -> Unit = {},
    val onDeleteCron: (CronTaskId) -> Unit = {},
    val onTogglePause: ((String, Boolean) -> Unit)? = null,
)

/** A cron task's id, as the host's cron API names it. */
@JvmInline
internal value class CronTaskId(val value: String)

/** A native schedule and the agent that owns it. */
@Immutable
internal data class NativeScheduleRef(val agentId: String, val scheduleId: String)

/** The row a delete confirmation was opened from; null when it is no longer listed. */
internal sealed interface ScheduleDeleteTarget {
    data class Cron(val id: CronTaskId) : ScheduleDeleteTarget

    data class Native(val ref: NativeScheduleRef) : ScheduleDeleteTarget
}

/**
 * Resolves [id] the way [SchedulesPageModel.defs] rendered it: a cron task in scope for the focused
 * agent wins over a native schedule with the same id, exactly as the merged list shows it.
 */
internal fun SchedulesPageState.deleteTarget(id: String): ScheduleDeleteTarget? {
    val cron = (crons + library.crons).firstOrNull { it.id == id && inFocus(it) }
    if (cron != null) return ScheduleDeleteTarget.Cron(CronTaskId(cron.id))
    val native = library.schedules.firstOrNull { it.id == id } ?: return null
    return ScheduleDeleteTarget.Native(NativeScheduleRef(native.agentId, native.id))
}

/** Only live cron tasks have pause/resume operations; native schedule IDs use a different API. */
internal fun SchedulesPageState.canTogglePause(id: CronTaskId): Boolean {
    if (id.value in library.pendingCronIds) return false
    return (crons + library.crons).any { it.id == id.value && it.controllable && inFocus(it) && hasWriter(it) }
}

/**
 * Whether [cron] is in the rows on screen: with no agent in scope every cron is, and a cron with no
 * agent belongs to all.
 */
private fun SchedulesPageState.inFocus(cron: CronTask): Boolean = scopeAgentId == null || cron.agentId in setOf(null, scopeAgentId)

/** The fleet view controls a cron through its own agent, so a cron with none has no writer there. */
private fun SchedulesPageState.hasWriter(cron: CronTask): Boolean = !showsFleet || cron.agentId != null

/**
 * The run history the page shows: in the fleet view narrowed to one agent, only that agent's
 * schedules' runs (a cron with no agent belongs to all).
 */
internal fun SchedulesPageState.scopedRunHistory(): Map<String, List<RunRecord>> {
    val scope = scopeAgentId?.takeIf { showsFleet } ?: return library.runHistory
    val tasks = crons + library.crons
    val knownIds = (library.schedules.map { it.id } + tasks.map { it.id }).toSet()
    val nativeIds = library.schedules.filter { it.agentId == scope }.map { it.id }
    val cronIds = tasks.filter { inFocus(it) }.map { it.id }
    val visibleIds = (nativeIds + cronIds).toSet()
    return library.runHistory.filterKeys { id -> id in visibleIds || id !in knownIds }
}

/** Only an active or paused cron (or one whose host reports no status) can be paused or resumed. */
private val CronTask.controllable: Boolean get() = status in CONTROLLABLE_CRON_STATUSES

private val CONTROLLABLE_CRON_STATUSES = setOf(null, "active", "paused")

internal fun SchedulesPageActions.delete(target: ScheduleDeleteTarget?) {
    when (target) {
        is ScheduleDeleteTarget.Cron -> onDeleteCron(target.id)
        is ScheduleDeleteTarget.Native -> onDeleteSchedule(target.ref)
        null -> Unit
    }
}

/** Host presentation: [showTitle] false when the host already titles the screen; [touch] sizes chips for fingers. */
@Immutable
internal data class SchedulesPageOptions(
    val showTitle: Boolean = true,
    val touch: Boolean = false,
    /** The view the page opens on; null picks by width (Week on a wide page, Agenda on a phone). */
    val initialView: SchedulesView? = null,
    /** A clock that does not tick (tests and previews); null follows the system clock. */
    val fixedClock: ScheduleClock? = null,
)

/** Test tags for the shared Schedules page. */
internal object SchedulesPageTags {
    const val PAGE = "schedules_page"
    const val NEW = LETTA_PAGE_PRIMARY_ACTION_TAG
    /** Pages the calendar back / forward by the view's range (a week, a month, an agenda page). */
    const val PREVIOUS_WEEK = "schedules_previous_week"
    const val NEXT_WEEK = "schedules_next_week"
    const val RANGE = "schedules_range"
    const val TODAY = "schedules_today"
    const val ZONE = LETTA_PAGE_CAPTION_TAG
    const val VIEW_BAR = "schedules_view_bar"
    /** The view switcher in the header, where a wide window carries it instead of [VIEW_BAR]. */
    const val VIEW_TABS = "schedules_view_tabs"
    const val PAUSED_FILTER = "schedules_paused_filter"
    const val EMPTY = "schedules_empty"
    const val ERROR = "schedules_error"
    const val RULES = "schedules_rules"
    const val DETAIL_SHEET = "schedules_detail_sheet"
    const val FORM = "schedules_form"
    const val FORM_NAME = "schedules_form_name"
    const val FORM_PROMPT = "schedules_form_prompt"
    const val FORM_PREVIEW = "schedules_form_preview"
    const val FORM_SUBMIT = "schedules_form_submit"

    fun tab(view: SchedulesView): String = "schedules_tab_${view.name.lowercase()}"

    fun view(view: SchedulesView): String = "schedules_view_${view.name.lowercase()}"

    /** One schedule's row in the Rules view. */
    fun rule(scheduleId: String): String = RosterListTag(RULES).row("$RULES_SECTION:$scheduleId").value

    internal const val RULES_SECTION = "rules"

    /** The "All agents" switch at the end of the navigator row. */
    const val ALL_AGENTS = "schedules_all_agents"

    /** The agent choices in the New-schedule form of an unfocused page. */
    const val FORM_AGENTS = "schedules_form_agents"

    fun cadence(label: String): String = "schedules_cadence_${label.lowercase().replace(' ', '_')}"
}

/** The page's clock, advanced every [NOW_TICK] so countdowns and the now line stay live. */
@Composable
private fun rememberTickingClock(): ScheduleClock {
    val zone = remember { TimeZone.currentSystemDefault() }
    var now by remember { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(NOW_TICK)
            now = Clock.System.now()
        }
    }
    return remember(now, zone) { ScheduleClock(now, zone) }
}

private val NOW_TICK = 30.seconds
