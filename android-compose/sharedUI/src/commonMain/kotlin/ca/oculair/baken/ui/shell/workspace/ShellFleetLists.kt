package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.data.chat.runtime.toChatConversationSummaries
import ca.oculair.baken.data.lens.WorkPlayLens
import ca.oculair.baken.data.lens.WorkPlayMode
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.shell.ShellRoute
import ca.oculair.baken.data.shell.toShellDestination
import ca.oculair.baken.ui.components.tabs.LettaTab
import ca.oculair.baken.ui.shell.header.UnifiedSearchDestination
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources

/**
 * The search over a host holding a conversation fleet and its roster: the conversations, the agents
 * and the focused agent fill [options]'s own empty seats, so the header and the palette share one
 * sources object. [options] takes the palette to the fleet's own pages by default —
 * [fleetPaletteDestinations] for the focused agent, so a pick opens its page for it; a host narrows
 * the options with its own seats (`copy`), or widens them.
 */
fun fleetSearchSources(
    agents: List<Agent>,
    fleet: List<Conversation>,
    focusedAgentId: AgentId?,
    options: UnifiedSearchSources = UnifiedSearchSources(
        destinations = fleetPaletteDestinations(agentId = focusedAgentId),
    ),
): UnifiedSearchSources = options.copy(
    conversations = fleet.toChatConversationSummaries(agents.associate { it.id.value to it.name }),
    agents = agents,
    agentId = focusedAgentId?.value,
)

/**
 * The palette's "Go to" rows for a fleet host: the lens's sections (Memory, Schedules, Channels and
 * Skills — [WorkPlayMode.Work]'s vocabulary by default), each a shell route for the focused
 * [agentId] the shared opener decodes into the host's own page.
 */
private fun fleetPaletteDestinations(
    mode: WorkPlayMode = WorkPlayMode.Work,
    agentId: AgentId? = null,
): List<UnifiedSearchDestination> = WorkPlayLens.navDestinations(mode)
    .map { section ->
        UnifiedSearchDestination(
            // The route is the one string that carries the agent's id (the shell's route model).
            id = ShellRoute.encode(section.toShellDestination(agentId?.value)),
            label = WorkPlayLens.destinationLabel(mode, section),
        )
    }
    // Picker rows are keyed by id: a section reached twice is listed once.
    .distinctBy { it.id }

/** A tab's title from the fleet: the conversation's summary, else its agent's name. */
fun fleetTabFor(fleet: List<Conversation>): (String) -> LettaTab? = { id ->
    fleet.firstOrNull { it.id.value == id }?.let {
        LettaTab(key = id, title = it.summary?.takeIf(String::isNotBlank) ?: it.agentName.orEmpty().ifBlank { "Chat" })
    }
}
