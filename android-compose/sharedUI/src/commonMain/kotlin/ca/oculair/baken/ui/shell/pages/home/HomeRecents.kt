package ca.oculair.baken.ui.shell.pages.home

import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.ui.shell.pages.home.cast.castGuard
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.home.FleetRecentConversation
import ca.oculair.baken.data.home.HomeShortcut
import ca.oculair.baken.util.time.TimeLabels
import ca.oculair.baken.ui.components.foundation.LettaSectionHeader
import ca.oculair.baken.ui.components.row.LettaListRowSpec
import ca.oculair.baken.ui.components.list.RosterListRow
import ca.oculair.baken.ui.components.list.RosterRowSlots
import ca.oculair.baken.ui.components.list.RosterRowState
import ca.oculair.baken.ui.mascot.AgentAvatar
import ca.oculair.baken.ui.theme.LettaDimens
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime

/**
 * Recent conversations, the body of Home at every width: newest first under Today / Yesterday /
 * Previous 7 days / Earlier, each row the agent's avatar, the title, "agent · last message" and
 * its age. A phone shows the latest few; a wide window everything the fleet aggregate carries.
 *
 * With no conversations the block is left out: a header over nothing, or a "See all" that opens an
 * empty list, would only be noise. "See all" draws only when there are more conversations than the
 * block shows.
 */
internal fun LazyListScope.homeRecents(page: HomePageScope) {
    val limit = if (page.wide) Int.MAX_VALUE else COMPACT_RECENT_LIMIT
    val shown = page.state.fleet.recent.take(limit)
    if (shown.isEmpty()) return
    val total = maxOf(page.state.fleet.recent.size, page.state.fleet.summary.totalConversations)
    item(key = "recents-header") { RecentsHeader(page, more = total > shown.size) }
    val groups = recentDayGroups(shown)
    groups.forEach { group ->
        item(key = "recents-${group.day.name}") { RecentDayLabel(group.day) }
        items(items = group.conversations, key = { "recent-${it.conversationId}" }) { conversation ->
            RecentRow(conversation, page)
        }
    }
    val home = page.actions as? HomePageController ?: return
    if (page.wide) item(key = "recent-page") { RecentPageEnd(home, shown.size) }
}

/** The RECENT caption; its "See all" link only when there is more than the block shows. */
@Composable
private fun RecentsHeader(page: HomePageScope, more: Boolean) {
    val tag = Modifier.castGuard(GUARD_RECENTS).testTag(HomePageTags.RECENTS)
    if (more) {
        SeeAllHeader(RECENT_LABEL, HomeShortcut.CONVERSATIONS, page, tag)
    } else {
        LettaSectionHeader(title = RECENT_LABEL, modifier = tag)
    }
}

@Composable
private fun RecentDayLabel(day: RecentDay) {
    Text(
        text = day.label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = LettaDimens.Space.sm, top = LettaDimens.Space.xs).testTag(HomePageTags.recentDay(day.name)),
    )
}

@Composable
internal fun RecentRow(
    conversation: FleetRecentConversation,
    page: HomePageScope,
    beforeOpen: () -> Unit = {},
    tag: String = HomePageTags.recent(conversation),
) {
    val subtitle = listOf(conversation.agentName, conversation.preview).filter { it.isNotBlank() }.joinToString(" · ")
    RosterListRow(
        spec = LettaListRowSpec(
            title = conversation.title,
            trailing = TimeLabels.ageLabel(conversation.updatedAtLabel),
            subtitle = subtitle.ifBlank { null },
        ),
        row = RosterRowState(onClick = { beforeOpen(); page.navigation.onOpenConversation(conversation) }),
        slots = RosterRowSlots(leading = { AgentAvatar(conversation.agentId, conversation.agentName, LettaDimens.Orb.md) }),
        modifier = Modifier.testTag(tag),
    )
}

/** The day buckets of the recents list, in display order. */
internal enum class RecentDay(val label: String) {
    TODAY("Today"),
    YESTERDAY("Yesterday"),
    WEEK("Previous 7 days"),
    EARLIER("Earlier"),
}

internal class RecentDayGroup(val day: RecentDay, val conversations: List<FleetRecentConversation>)

/**
 * [recent] bucketed by local calendar day, keeping its order inside each bucket. An undated row (a
 * local "Queued" one) is today's: it is the newest thing the user did.
 */
internal fun recentDayGroups(
    recent: List<FleetRecentConversation>,
    now: Instant = Clock.System.now(),
    zone: TimeZone = TimeZone.currentSystemDefault(),
): List<RecentDayGroup> {
    val today = now.toLocalDateTime(zone).date
    return recent
        .groupBy { conversation ->
            conversation.updatedAt?.let { recentDay(it.toLocalDateTime(zone).date.daysUntil(today)) } ?: RecentDay.TODAY
        }
        .entries
        .sortedBy { it.key.ordinal }
        .map { RecentDayGroup(it.key, it.value) }
}

private fun recentDay(daysAgo: Int): RecentDay = when {
    daysAgo <= 0 -> RecentDay.TODAY
    daysAgo == 1 -> RecentDay.YESTERDAY
    daysAgo < DAYS_PER_WEEK -> RecentDay.WEEK
    else -> RecentDay.EARLIER
}

private const val RECENT_LABEL = "Recent"
private const val COMPACT_RECENT_LIMIT = 6
private const val DAYS_PER_WEEK = 7

/** Recent's heading is guarded: the greeting's mascots never stand over it. */
private const val GUARD_RECENTS = "home-recents"
