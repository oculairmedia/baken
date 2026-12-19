package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.shell.SessionShellChatPort
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.ui.search.LettaSearchRow
import ca.oculair.baken.ui.shell.header.UnifiedSearchHit
import ca.oculair.baken.ui.shell.header.UnifiedSearchKind
import ca.oculair.baken.ui.shell.header.UnifiedSearchQuery
import ca.oculair.baken.ui.shell.header.UnifiedSearchSurface
import ca.oculair.baken.ui.shell.header.UnifiedShellSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The palette's "Go to" rows on a fleet host: each carries the focused agent, so a pick opens its
 * page for the agent the row was built for — the shell's focus follows the row, never silently
 * keeping another agent's focus. (The shell's route model keeps the agent in the focus, so the
 * memory page binds it there: memoryForFocus(memory, currentFocus.agentId).)
 */
class UnifiedSearchDestinationsTest {
    private val agent = AgentId("agent-1")

    @Test
    fun pickingAGoToRowOpensItsPageForTheAgentItWasBuiltFor() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat(agent.value))
        val navigator = ShellWorkspaceNavigator(workspace, SessionShellChatPort())
        val sources = fleetSearchSources(emptyList(), emptyList(), agent)
        val paletteRows = UnifiedShellSearch.sections(UnifiedSearchQuery("memory", surface = UnifiedSearchSurface.Palette), sources)
        val memory = paletteRows.single { it.title == "Go to" }.rows.single { it.label == "Memory" }

        // The person re-focuses another agent before picking the row the palette built for agent-1.
        navigator.openAgent(AgentId("agent-2"))
        assertEquals(AgentId("agent-2"), workspace.currentFocus.agentId)

        navigator.openSearchHit(UnifiedShellSearch.hitOf(memory)!!)

        assertEquals(ShellDestination.Memory::class, workspace.page::class)
        assertEquals(agent, workspace.currentFocus.agentId)
    }

    /** Each id carries the focused agent — never another agent's — or nothing, when none is focused. */
    @Test
    fun goToRowsCarryTheFocusedAgent() {
        val focused = fleetSearchSources(emptyList(), emptyList(), agent).destinations
        val unfocused = fleetSearchSources(emptyList(), emptyList(), null).destinations

        assertEquals(listOf("memory?agent=agent-1"), focused.filter { it.label == "Memory" }.map { it.id })
        assertTrue(unfocused.filter { it.label == "Memory" }.all { it.id == "memory" })

        val pick = focused.first { it.label == "Memory" }.id
        assertEquals(
            UnifiedSearchHit(UnifiedSearchKind.Destinations, pick),
            UnifiedShellSearch.hitOf(LettaSearchRow(UnifiedShellSearch.rowId(UnifiedSearchKind.Destinations, pick), "")),
        )
    }
}
