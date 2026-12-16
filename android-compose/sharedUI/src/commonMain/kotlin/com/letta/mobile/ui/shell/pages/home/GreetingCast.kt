package com.letta.mobile.ui.shell.pages.home

import androidx.compose.runtime.Immutable
import com.letta.mobile.data.home.FleetAgentStat
import com.letta.mobile.data.home.HomeAgentRef
import com.letta.mobile.data.home.greeting.GreetingMood
import com.letta.mobile.data.home.greeting.GreetingStatusAgent

/**
 * Who the greeting may put on stage, in order; how many conversation updates each had today (the
 * cast's activity: the busiest stand nearest the corner); and the fleet's figures, which a tapped
 * mascot's stats card looks its agent up in only when it opens.
 */
@Immutable
internal data class GreetingCast(
    val agents: List<HomeAgentRef>,
    val updatesToday: Map<String, Int> = emptyMap(),
    val fleet: List<FleetAgentStat> = emptyList(),
    val openAgent: ((String) -> Unit)? = null,
) {
    fun statusAgents(mood: (String) -> GreetingMood): List<GreetingStatusAgent> {
        val running = fleet.filter { it.running }.associateBy { it.agentId }
        val visible = agents.map { agent ->
            val current = mood(agent.id)
            val active = current == GreetingMood.IDLE && agent.id in running
            GreetingStatusAgent(agent.name, if (active) GreetingMood.WORKING else current, updatesToday[agent.id] ?: 0)
        }
        return visible + running.values.filterNot { stat -> agents.any { it.id == stat.agentId } }
            .map { GreetingStatusAgent(it.name, GreetingMood.WORKING) }
    }
}
