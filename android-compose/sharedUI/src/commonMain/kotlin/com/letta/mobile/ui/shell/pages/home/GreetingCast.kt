package com.letta.mobile.ui.shell.pages.home

import androidx.compose.runtime.Immutable
import com.letta.mobile.data.home.FleetAgentStat
import com.letta.mobile.data.home.HomeAgentRef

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
)
