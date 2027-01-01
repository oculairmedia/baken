package ca.oculair.baken.ui.shell.header

import ca.oculair.baken.data.canvas.CanvasDocument
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.search.MessageSearchHit
import ca.oculair.baken.ui.search.LettaSearchRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedShellSearchTest {
    @Test
    fun lateAnswerDropped() = kotlinx.coroutines.test.runTest {
        val pages = SearchPages()
        val old = pages.start()
        val current = pages.start()
        pages.publish(current, ca.oculair.baken.data.search.RecentResult(attemptedReads = 2))
        pages.publish(old, ca.oculair.baken.data.search.RecentResult(attemptedReads = 1))
        assertEquals(2, pages.answer?.attemptedReads)
    }

    @Test
    fun exactBeyondTwenty() {
        val first = ca.oculair.baken.data.search.RecentResult()
        assertTrue(first != first.copy(building = true))
        val many = List(21) { MessageSearchHit("c", "a", "m-$it", "sample") }
        val section = UnifiedShellSearch.sections(UnifiedSearchQuery("sample"), UnifiedSearchSources(), many)
        assertEquals(21, section.single().rows.size)
        val titles = List(21) { "Rebuild $it" } + listOf("Build log", "Build")
        val sources = UnifiedSearchSources(settings = titles.map { UnifiedSettingsOption("group", "section", it) })
        val rows = UnifiedShellSearch.sections(UnifiedSearchQuery(" build "), sources).single().rows
        assertEquals(listOf("Build", "Build log", "Rebuild 0"), rows.take(3).map { it.label })
    }

    @Test
    fun ownerOnlyLast() {
        val sources = UnifiedSearchSources(conversations = listOf(
            conversation("1", "Other", "a").copy(agentName = "Build"),
            conversation("2", "Rebuild", "b"),
        ))
        val rows = UnifiedShellSearch.sections(UnifiedSearchQuery("build"), sources).single().rows
        assertEquals(listOf("Rebuild", "Other"), rows.map { it.label })
    }

    @Test
    fun blankAndScopesStable() {
        val options = listOf("Z", "A").map { UnifiedSettingsOption("group", "section", it) }
        val sources = UnifiedSearchSources(settings = options, conversations = listOf(conversation("1", "Z", "a")))
        val query = UnifiedSearchQuery(" ", scopeId = UnifiedSearchKind.Settings.id, filterToAgent = true)
        assertEquals(listOf("Z", "A"), UnifiedShellSearch.sections(query, sources).single().rows.map { it.label })
    }

    private val sources = UnifiedSearchSources(
        conversations = listOf(
            conversation("c-1", "Plan the release", agentId = "a-1"),
            conversation("c-2", "Plan dinner", agentId = "a-2"),
        ),
        agents = listOf(Agent(id = AgentId("a-1"), name = "Planner"), Agent(id = AgentId("a-2"), name = "Writer")),
        agentId = "a-1",
    )

    @Test
    fun rowIdsRoundTripToTheirKind() {
        val id = UnifiedShellSearch.rowId(UnifiedSearchKind.Canvases, "canvas:1")
        assertEquals(UnifiedSearchHit(UnifiedSearchKind.Canvases, "canvas:1"), UnifiedShellSearch.hitOf(LettaSearchRow(id, "")))
        assertNull(UnifiedShellSearch.hitOf(LettaSearchRow("nope", "")))
        assertNull(UnifiedShellSearch.hitOf(LettaSearchRow("unknown:1", "")))
    }

    @Test
    fun filterToAgentNarrowsConversationsButNotAgents() {
        val sections = UnifiedShellSearch.sections(UnifiedSearchQuery("plan", filterToAgent = true), sources)
        assertEquals(listOf("Plan the release"), sections.single { it.title == "Conversations" }.rows.map { it.label })
        assertEquals(listOf("Planner"), sections.single { it.title == "Agents" }.rows.map { it.label })
    }

    @Test
    fun widenedSearchAndScopes() {
        val all = UnifiedShellSearch.sections(UnifiedSearchQuery("plan", filterToAgent = false), sources)
        assertEquals(2, all.single { it.title == "Conversations" }.rows.size)
        val agentQuery = UnifiedSearchQuery("", filterToAgent = false, scopeId = UnifiedSearchKind.Agents.id)
        val agentsOnly = UnifiedShellSearch.sections(agentQuery, sources)
        assertEquals(listOf("Agents"), agentsOnly.map { it.title })
    }

    /** letta-mobile-ckmub.3.9: message text joins the results, scoped like conversations, and opens its conversation. */
    @Test
    fun messageHitsAreAResultSectionThatOpensTheirConversation() {
        val hits = listOf(
            MessageSearchHit("c-1", "a-1", "m-1", "Ask Emmanuel about it"),
            MessageSearchHit("c-2", "a-2", "m-2", "emmanuel said hi"),
        )
        val wide = UnifiedShellSearch.sections(UnifiedSearchQuery("emmanuel"), sources, hits)
        val messages = wide.single { it.title == "Messages" }.rows
        assertEquals(listOf("Ask Emmanuel about it", "emmanuel said hi"), messages.map { it.label })
        assertEquals("Plan the release", messages.first().sublabel)
        assertEquals(UnifiedSearchHit(UnifiedSearchKind.Messages, "c-1", "m-1", "a-1"), UnifiedShellSearch.hitOf(messages.first()))
        assertEquals("m-1", UnifiedShellSearch.hitOf(messages.first())?.messageIdentity)

        val scoped = UnifiedShellSearch.sections(UnifiedSearchQuery("emmanuel", filterToAgent = true), sources, hits)
        assertEquals(1, scoped.single { it.title == "Messages" }.rows.size)
        assertTrue(UnifiedShellSearch.sections(UnifiedSearchQuery(""), sources, hits).none { it.title == "Messages" })
    }

    /** The header keeps only its own kinds, the palette adds destinations; both are the same search. */
    @Test
    fun eachSurfaceCoversItsOwnKinds() {
        val withPages = sources.copy(destinations = listOf(UnifiedSearchDestination("Settings", "Settings")))
        val header = UnifiedShellSearch.sections(UnifiedSearchQuery("settings"), withPages)
        val palette = UnifiedShellSearch.sections(UnifiedSearchQuery("settings", surface = UnifiedSearchSurface.Palette), withPages)
        assertTrue(header.none { it.title == "Go to" })
        assertEquals(listOf("Settings"), palette.single { it.title == "Go to" }.rows.map { it.label })
        assertTrue(UnifiedShellSearch.scopesFor(UnifiedSearchSurface.Palette).any { it.id == UnifiedSearchKind.Canvases.id })
        assertTrue(UnifiedShellSearch.scopes.any { it.id == UnifiedSearchKind.Messages.id })
    }

    /** The palette finds a canvas by its title, like the header does (an Android palette searches the canvas library). */
    @Test
    fun thePaletteFindsCanvasesLikeTheHeader() {
        val withCanvases = sources.copy(canvases = listOf(CanvasDocument(id = CanvasId("board-1"), title = "Release board")))
        val canvas = UnifiedSearchKind.Canvases.id

        val palette = UnifiedShellSearch.sections(UnifiedSearchQuery("release", surface = UnifiedSearchSurface.Palette), withCanvases)
        val header = UnifiedShellSearch.sections(UnifiedSearchQuery("release"), withCanvases)

        assertEquals(listOf("Release board"), palette.single { it.title == "Canvases" }.rows.map { it.label })
        assertEquals(palette.single { it.title == "Canvases" }.rows, header.single { it.title == "Canvases" }.rows)
        assertTrue(UnifiedShellSearch.scopesFor(UnifiedSearchSurface.Palette).any { it.id == canvas })
    }

    @Test
    fun aLongMessageIsShownAroundWhatMatched() {
        val text = "x".repeat(200) + " the deploy finished " + "y".repeat(200)
        val shown = UnifiedShellSearch.snippet(MessageSearchHit("c-1", null, "m-1", text), UnifiedSearchQuery("deploy"))
        assertTrue("deploy" in shown, shown)
        assertTrue(shown.startsWith("…") && shown.endsWith("…"), shown)
    }

    private fun conversation(id: String, title: String, agentId: String) = ChatConversationSummary(
        id = id,
        title = title,
        agentName = agentId,
        updatedAtLabel = "2026-10-01T00:00:00Z",
        lastMessagePreview = "",
        agentId = agentId,
    )
}
