package com.letta.mobile.ui.mascot

import com.letta.mobile.data.home.greeting.GreetingMood
import com.letta.mobile.data.home.greeting.GreetingRunTally
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.presence.AgentActivityKind
import com.letta.mobile.data.presence.AgentPresence
import com.letta.mobile.data.presence.RunEdges

/*
 * What the Home greeting reads from an agent's presence, folded here beside the director's own
 * mapping (MascotPresenceSignals) so the greeting itself never touches presence types.
 */

/** [agent]'s presence as a greeting mood; no presence reads as idle. */
internal fun MascotIdentityRegistry.greetingMood(agent: AgentId): GreetingMood = presence[agent.value].greetingMood()

/** How many of [agent]'s runs have ended, well and not, as its presence counts them. */
internal fun MascotIdentityRegistry.greetingRunTally(agent: AgentId): GreetingRunTally {
    val edges = presence[agent.value]?.edges ?: return GreetingRunTally()
    return GreetingRunTally(ok = edges.completed, notOk = edges.failed + edges.cancelled)
}

internal fun AgentPresence?.greetingMood(): GreetingMood = when {
    this == null -> GreetingMood.IDLE
    error -> GreetingMood.ERROR
    awaitingApproval -> GreetingMood.WAITING
    activity == AgentActivityKind.THINKING -> GreetingMood.THINKING
    activity != AgentActivityKind.IDLE -> GreetingMood.WORKING
    dreaming -> GreetingMood.ASLEEP
    else -> GreetingMood.IDLE
}

/**
 * What [agent] has been up to while the app ran, as label/value rows for the greeting's stats card:
 * how it is doing, what was said to it, the tools it reached for (and its favourite, from [toolUses]),
 * and how its runs ended.
 */
internal fun MascotIdentityRegistry.greetingLiveFacts(agent: AgentId): List<Pair<String, String>> {
    val now = presence[agent.value]
    val edges = now?.edges ?: RunEdges.NONE
    val favourite = toolUses[agent.value].orEmpty().entries
        .maxWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key })?.key
    return listOf(
        "Mood" to now.moodLine(),
        "Messages" to "${edges.sent} this session",
        "Tools used" to "${edges.toolsStarted} calls",
        "Favourite" to (favourite ?: NOTHING_YET),
        "Runs" to "${edges.completed} done · ${edges.failed + edges.cancelled} missed",
    )
}

/** The mood as a playful line, naming the tool in hand when there is one. */
private fun AgentPresence?.moodLine(): String = when (greetingMood()) {
    GreetingMood.WORKING -> this?.toolName?.let { "Busy with $it" } ?: "Hard at work"
    GreetingMood.THINKING -> "Deep in thought"
    GreetingMood.WAITING -> "Waiting on you"
    GreetingMood.ERROR -> "Hit a snag"
    GreetingMood.ASLEEP -> "Dreaming"
    GreetingMood.OFFLINE -> "Out of reach"
    else -> "Taking it easy"
}

private const val NOTHING_YET = "Nothing yet"
