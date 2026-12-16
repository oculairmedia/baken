package com.letta.mobile.ui.shell.workspace

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.shell.SessionShellChatPort
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellWorkspaceNavigator
import com.letta.mobile.data.shell.ShellWorkspaceState
import com.letta.mobile.ui.shell.header.UnifiedSearchHit
import com.letta.mobile.ui.shell.header.UnifiedSearchQuery
import com.letta.mobile.ui.shell.header.UnifiedSearchSurface
import com.letta.mobile.ui.shell.header.UnifiedShellSearch
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The palette's "Go to" pages on a fleet host: each row is the focused agent's page, so picking one
 * opens it for that agent (the shell keeps a Memory row's agent in the route, rather than an
 * agent-less page the pick would have to re-focus).
 */
class UnifiedSearchDestinationsTest {
    private val agent = AgentId("agent-1")

    @Test
    fun pickingMemoryOpensItForTheFocusedAgent() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat(agent.value))
        val navigator = ShellWorkspaceNavigator(workspace, SessionShellChatPort())
        val sources = fleetSearchSources(emptyList(), emptyList(), agent)
        val palette = UnifiedShellSearch.sections(UnifiedSearchQuery("memory", surface = UnifiedSearchSurface.Palette), sources)
        val memory = palette.single { it.title == "Go to" }.rows.single { it.label == "Memory" }

        navigator.openSearchHit(UnifiedShellSearch.hitOf(memory)!!)

        assertEquals(ShellDestination.Memory(agent.value), workspace.page)
    }

    /** A "Go to" row never points at another agent's page: each id carries the focused agent, or nothing was focused. */
    @Test
    fun goToRowsCarryOnlyTheFocusedAgent() {
        val focused = fleetSearchSources(emptyList(), emptyList(), agent).destinations
        val unfocused = fleetSearchSources(emptyList(), emptyList(), null).destinations

        assertEquals(listOf("memory?agent=agent-1"), focused.filter { it.label == "Memory" }.map { it.id })
        assertEquals(listOf("memory"), unfocused.filter { it.label == "Memory" }.map { it.id })

        val pick = UnifiedSearchHit(
            com.letta.mobile.ui.shell.header.UnifiedSearchKind.Destinations,
            focused.first { it.label == "Memory" }.id,
        )
        com.letta.mobile.ui.shell.header.UnifiedSearchHit // touched for import clarity
        assertEquals(pick, UnifiedShellSearch.hitOf(pick.let { com.letta.mobile.ui.search.LettaSearchRow(pick.kind.id + ":" + pick.id, "") })!!)
    }
}
