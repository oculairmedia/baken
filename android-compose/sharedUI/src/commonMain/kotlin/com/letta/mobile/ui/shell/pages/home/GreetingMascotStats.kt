package com.letta.mobile.ui.shell.pages.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.letta.mobile.data.home.FleetAgentStat
import com.letta.mobile.data.home.HomeAgentRef
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.ui.components.LettaFactsPopover
import com.letta.mobile.ui.components.LettaToolCardFact
import com.letta.mobile.ui.mascot.LocalMascotRegistry
import com.letta.mobile.ui.mascot.greetingLiveFacts
import com.letta.mobile.util.time.TimeLabels
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A tapped mascot's stats card: the shared facts popover, anchored under the mascot, with a few fun
 * figures about [agent] from what the app already knows: what it has been up to while the app ran
 * (the mascot registry's presence and tool tally) and its fleet figures ([stat]).
 */
@Composable
internal fun GreetingMascotStats(agent: HomeAgentRef, stat: FleetAgentStat?, onDismiss: () -> Unit) {
    val registry = LocalMascotRegistry.current
    val now = remember { Clock.System.now() }
    val facts = registry.greetingLiveFacts(AgentId(agent.id)) + fleetFacts(stat, now)
    val rows = facts.map { LettaToolCardFact(it.first, it.second) }
    LettaFactsPopover(expanded = true, onDismiss = onDismiss, title = agent.name, facts = rows)
}

/**
 * The card's fleet rows, label to value: its chats, its streak and active days over the fleet's
 * window, when it was last seen and on what model.
 */
internal fun fleetFacts(stat: FleetAgentStat?, now: Instant): List<Pair<String, String>> {
    val byDay = stat?.activityByDay.orEmpty()
    return listOf(
        "Chats" to "${stat?.conversationCount ?: 0}",
        "Streak" to streakLabel(byDay),
        "Active days" to if (byDay.isEmpty()) NONE else "${byDay.count { it > 0 }} of ${byDay.size} days",
        "Last seen" to (stat?.lastActivity?.let { lastSeen(it, now) } ?: NOTHING_YET),
        "Model" to (stat?.modelLabel ?: NONE),
    )
}

/** Days in a row with activity, ending today (the fleet's last day). */
private fun streakLabel(byDay: List<Int>): String {
    val streak = byDay.asReversed().takeWhile { it > 0 }.size
    return if (streak == 0) "Fresh start" else "$streak day${if (streak == 1) "" else "s"}"
}

private fun lastSeen(at: Instant, now: Instant): String {
    val age = TimeLabels.age(at, now)
    return if (age == JUST_NOW) "Just now" else "$age ago"
}

private const val JUST_NOW = "now"
private const val NOTHING_YET = "Nothing yet"
private const val NONE = "—"
