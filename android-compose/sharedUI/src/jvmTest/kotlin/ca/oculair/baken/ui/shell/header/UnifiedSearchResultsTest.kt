@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.header

import ca.oculair.baken.ui.shell.workspace.search.connected
import ca.oculair.baken.ui.shell.workspace.search.connectedCatalog
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import ca.oculair.baken.ui.search.LettaSearchSource
import ca.oculair.baken.ui.search.enter
import ca.oculair.baken.ui.shell.palette.rememberPaletteResults
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.chat.conversations.ConversationManagementPrefs
import ca.oculair.baken.data.chat.runtime.ChatGateway
import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.chat.runtime.ConversationDeleteBehavior
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellDestination
import kotlinx.coroutines.flow.emptyFlow
import java.lang.reflect.Proxy
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.data.search.MessageSearchHit
import kotlinx.coroutines.CompletableDeferred
import ca.oculair.baken.ui.shell.conversations.ShellTimelineChatBinding
import ca.oculair.baken.ui.shell.conversations.rememberShellTimelineChat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlin.test.assertTrue

import ca.oculair.baken.data.search.MessageSearchCapabilities
import ca.oculair.baken.data.search.RecentResult
import ca.oculair.baken.data.search.MessageSearchMode
import ca.oculair.baken.data.search.MessageSearchQuery
import ca.oculair.baken.data.search.MessageSearchRole
import ca.oculair.baken.data.search.MessageSearchSelection
import ca.oculair.baken.data.search.MessageSearchSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The unified search carries the requested scopes, message mode, roles and preparation status. */
class UnifiedSearchResultsTest {
    private class PageTransport : ca.oculair.baken.data.transport.api.NoOpChannelTransport() {
        override val hostCapabilities = setOf("chat.search")
        var calls = 0
        override suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
            val page = calls++
            val hits = List(20) { i ->
                """{"conversation_id":"c","agent_id":"a","message_id":"$page-$i","snippet":"sample","date":"","role":"user"}"""
            }
            val json = kotlinx.serialization.json.Json.parseToJsonElement("""{"hits":[${hits.joinToString()}],"building":false}""")
            return AppServerInboundFrame.AdminRpcResponse("request", true, json)
        }
    }

    @Test
    fun refreshedFleetKeepsPages() = runComposeUiTest {
        val transport = PageTransport()
        val fleet = mutableStateOf(emptyList<ChatConversationSummary>())
        lateinit var result: UnifiedSearchResults
        setContent {
            val sources = UnifiedSearchSources(conversations = fleet.value).connected(transport)
            result = rememberUnifiedSearch(UnifiedSearchQuery("sample"), sources)
        }
        mainClock.advanceTimeBy(500)
        runOnIdle { checkNotNull(result.more).invoke() }
        mainClock.advanceTimeBy(500)
        runOnIdle { fleet.value = listOf(ChatConversationSummary("c", "title", "name", "now", "")) }
        mainClock.advanceTimeBy(500)
        runOnIdle {
            assertEquals(2, transport.calls)
            assertEquals(40, result.sections.single { it.title == "Messages" }.rows.size)
        }
    }

    @Test
    fun paletteMore() = runComposeUiTest {
        val transport = PageTransport()
        lateinit var result: ca.oculair.baken.ui.shell.palette.PaletteResults
        val catalog = mutableStateOf(emptyList<Conversation>())
        setContent { result = rememberPaletteResults(connectedCatalog(transport, catalog.value, emptyMap()), "sample") }
        mainClock.advanceTimeBy(500)
        runOnIdle {
            assertEquals(1, transport.calls)
            assertTrue(result.loadMore(ca.oculair.baken.ui.search.LettaSearchRow(MORE_MESSAGES, "More")))
        }
        mainClock.advanceTimeBy(500)
        runOnIdle { catalog.value = listOf(Conversation(ConversationId("c"), AgentId("a"))) }
        mainClock.advanceTimeBy(500)
        runOnIdle { assertEquals(2, transport.calls) }
    }

    private val large = UnifiedSearchSources(settings = List(1500) {
        UnifiedSettingsOption("group$it", "section", if (it == 499) "Ada" else "Adam $it")
    })

    @Test
    fun headerRetainsRowsAndEnterUsesFullQuery() = runComposeUiTest {
        lateinit var slot: SearchSlot
        val opened = mutableListOf<String>()
        val counts = mutableListOf<Int>()
        val catalog = mutableStateOf(large)
        setContent {
            slot = rememberShellSearchSlot(null, ShellSearchContext(), catalog.value) { opened += it.id }
            SideEffect { counts += slot.sections.sumOf { it.rows.size } }
        }
        for (text in listOf("a", "ad", "ada")) runOnIdle { slot.onQuery(text) }
        runOnIdle {
            val source = LettaSearchSource(slot.query, slot.onQuery, slot.sections, slot.onRowSelected)
            assertTrue(source.enter {})
        }
        runOnIdle {
            assertEquals(listOf("group499"), opened)
            catalog.value = large.copy(settings = large.settings.reversed())
        }
        runOnIdle { assertTrue(counts.all { it > 0 }) }
    }

    @Test
    fun paletteRetainsRowsWhileTypingAndRefreshing() = runComposeUiTest {
        val catalog = mutableStateOf(large)
        val text = mutableStateOf("")
        val counts = mutableListOf<Int>()
        var top: String? = null
        setContent {
            val results = rememberPaletteResults(catalog.value, text.value)
            SideEffect {
                counts += results.sections.sumOf { it.items.size }
                top = results.sections.firstOrNull()?.items?.firstOrNull()?.value?.label
            }
        }
        for (query in listOf("a", "ad", "ada")) runOnIdle { text.value = query }
        runOnIdle { catalog.value = large.copy(settings = large.settings.reversed()) }
        runOnIdle {
            assertEquals("Ada", top)
            assertTrue(counts.all { it > 0 })
        }
    }

    @Test
    fun sameTextRefreshKeepsClicks() = runComposeUiTest {
        val catalog = mutableStateOf(large)
        val opened = mutableListOf<String>()
        lateinit var slot: SearchSlot
        var clicked = false
        setContent {
            slot = rememberShellSearchSlot(null, ShellSearchContext(), catalog.value) { opened += it.id }
            SideEffect {
                if (catalog.value !== large && !clicked) {
                    clicked = true
                    slot.onRowSelected(slot.sections.first().rows[1])
                }
            }
        }
        runOnIdle { slot.onQuery("ada") }
        runOnIdle { catalog.value = large.copy(settings = large.settings.reversed()) }
        runOnIdle { assertEquals(listOf("group0"), opened) }
    }

    @Test
    fun refreshingCatalogKeepsShownMessages() = runComposeUiTest {
        val slow = SlowSource()
        val catalog = mutableStateOf(large.copy(messageSearch = slow))
        val observed = mutableListOf<Boolean>()
        setContent {
            val result = rememberUnifiedSearch(UnifiedSearchQuery("ada"), catalog.value)
            SideEffect { observed += result.sections.any { it.title == "Messages" } }
        }
        slow.answer.complete(RecentResult(listOf(MessageSearchHit("c", null, "m", "Ada"))))
        mainClock.advanceTimeBy(500)
        runOnIdle {
            assertTrue(observed.last())
            observed.clear()
            catalog.value = catalog.value.copy(settings = large.settings.reversed())
        }
        runOnIdle { assertTrue(observed.isNotEmpty() && observed.all { it }) }
    }

    private class SlowSource : MessageSearchSource {
        override val capabilities = MessageSearchCapabilities.LOCAL
        val answer = CompletableDeferred<RecentResult>()
        override suspend fun search(query: MessageSearchQuery): RecentResult = answer.await()
    }

    @Test
    fun metadataBeforeSlowMessages() = runComposeUiTest {
        val slow = SlowSource()
        val inputs = UnifiedSearchSources(settings = listOf(UnifiedSettingsOption("g", "s", "Ada")), messageSearch = slow)
        lateinit var results: UnifiedSearchResults
        setContent { results = rememberUnifiedSearch(UnifiedSearchQuery("Ada"), inputs) }
        runOnIdle {
            assertEquals("Ada", results.sections.single().rows.single().label)
            assertTrue(results.searchingMessages)
            slow.answer.complete(RecentResult(listOf(MessageSearchHit("c", null, "m", "Ada message"))))
        }
        mainClock.advanceTimeBy(500)
        runOnIdle { assertEquals(listOf("Settings", "Messages"), results.sections.map { it.title }) }
    }

    @Test
    fun lateABAAndSourceSwap() = runComposeUiTest {
        val original = SlowSource()
        val source = mutableStateOf(original)
        val text = mutableStateOf("A")
        lateinit var results: UnifiedSearchResults
        mainClock.autoAdvance = false
        setContent { results = rememberUnifiedSearch(UnifiedSearchQuery(text.value), sources.copy(messageSearch = source.value)) }
        original.answer.complete(RecentResult(listOf(MessageSearchHit("c", null, "m", "A"))))
        mainClock.advanceTimeBy(500)
        runOnIdle { assertTrue(results.sections.isNotEmpty()); text.value = "B" }
        mainClock.advanceTimeByFrame()
        runOnIdle { text.value = "A" }
        mainClock.advanceTimeByFrame()
        runOnIdle { assertTrue(results.sections.isEmpty()) }
        mainClock.advanceTimeBy(500)
        runOnIdle { source.value = SlowSource() }
        mainClock.advanceTimeByFrame()
        runOnIdle { assertTrue(results.sections.isEmpty()) }
    }

    private val search = object : MessageSearchSource {
        override val capabilities = MessageSearchCapabilities.LOCAL

        override suspend fun search(query: MessageSearchQuery): RecentResult = RecentResult()
    }
    private val sources = UnifiedSearchSources(agentId = "a-1", messageSearch = search)

    @Test
    fun agentOnlySearchDoesNotPrepareConversationsButChangingScopeDoes() = runComposeUiTest {
        var calls = 0
        val prepare: suspend (AgentId?) -> Unit = { calls++ }
        val query = mutableStateOf(UnifiedSearchQuery("needle", scopeId = UnifiedSearchKind.Agents.id))
        mainClock.autoAdvance = false
        setContent { rememberUnifiedSearchSections(query.value, UnifiedSearchSources(prepareConversations = prepare)) }
        mainClock.advanceTimeBy(500)
        waitForIdle()
        assertEquals(0, calls, "an Agents-only query must not trigger conversation paging")
        runOnIdle { query.value = query.value.copy(scopeId = UnifiedSearchKind.Conversations.id) }
        mainClock.advanceTimeBy(500)
        waitForIdle()
        assertEquals(1, calls, "the unchanged text must prepare when the scope changes to Conversations")
    }

    @Test
    fun transientPreparationFailureRetriesWithoutChangingTheQuery() = runComposeUiTest(
        effectContext = CoroutineExceptionHandler { _, _ -> },
    ) {
        var calls = 0
        val prepare: suspend (AgentId?) -> Unit = {
            calls++
            if (calls == 1) error("Temporary conversation outage")
        }
        mainClock.autoAdvance = false
        setContent { rememberUnifiedSearchSections(UnifiedSearchQuery("needle"), UnifiedSearchSources(prepareConversations = prepare)) }
        mainClock.advanceTimeBy(3_000)
        waitForIdle()
        assertEquals(2, calls, "a transient preparation failure must retry the same query")
    }

    @Test
    fun preparationFailureIsVisibleAlongsideSearchResults() = runComposeUiTest(
        effectContext = CoroutineExceptionHandler { _, _ -> },
    ) {
        var status: String? = null
        val prepare: suspend (AgentId?) -> Unit = { error("Temporary conversation outage") }
        mainClock.autoAdvance = false
        setContent {
            status = rememberUnifiedSearch(UnifiedSearchQuery("needle"), UnifiedSearchSources(prepareConversations = prepare)).status
        }
        mainClock.advanceTimeBy(500)
        waitForIdle()
        assertTrue(status.orEmpty().contains("Some conversations"), "partial search needs a visible warning")
    }

    @Test
    fun persistedAgentPinsRemainAvailableWithoutAConversationOwner() = runComposeUiTest {
        val binding = ShellTimelineChatBinding<ChatSessionPort>(
            workspace = ShellWorkspaceState(), session = "offline", connection = BackendConnectionStatus.Unconfigured,
            agents = emptyList(), preferences = ca.oculair.baken.ui.shell.conversations.TimelineConversationPreferences(
                ConversationManagementPrefs(), pinnedAgents = setOf(AgentId("pinned-offline")),
            ), backend = { null }, open = { _, _, _ -> null }, close = {},
        )
        var pins = emptySet<String>()
        setContent { pins = rememberShellTimelineChat(binding).list.pinnedAgentIds }
        waitForIdle()
        assertEquals(setOf("pinned-offline"), pins)
    }

    @Test
    fun focusedPagesWaitForVisibilityAndResumeWhenTheRosterArrives() = runComposeUiTest {
        val agent = AgentId("late-agent")
        val recent = Conversation(ConversationId("late-recent"), agent)
        val archived = Conversation(ConversationId("late-archived"), agent, archived = true)
        val rows = listOf(recent, archived)
        val reads = mutableListOf<AgentId>()
        val unexpected = Proxy.newProxyInstance(ChatGateway::class.java.classLoader, arrayOf(ChatGateway::class.java)) {
                _, method, _ -> error("Unexpected gateway call: ${method.name}")
        } as ChatGateway
        val gateway = object : ChatGateway by unexpected {
            override val conversationChanges = emptyFlow<Pair<ConversationId, AgentId?>>()
            override val deleteBehavior = ConversationDeleteBehavior.Permanent
            override suspend fun listRecentConversations(limit: Int, after: ConversationId?): List<Conversation> {
                require(limit == 30)
                require(after == null)
                return listOf(recent)
            }
            override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> {
                require(page.agent == agent)
                require(page.after == null)
                require(page.archiveStatus == "all")
                reads += page.agent
                return rows.take(page.limit)
            }
            override suspend fun getConversation(conversationId: String): Conversation = rows.single { it.id.value == conversationId }
        }
        val agents = mutableStateOf(emptyList<Agent>())
        val workspace = ShellWorkspaceState(ShellDestination.Chat()).apply { focusedAgentId = agent }
        var owner: ca.oculair.baken.data.chat.conversations.TimelineConversations? = null
        setContent {
            owner = rememberShellTimelineChat(ShellTimelineChatBinding<ChatSessionPort>(
                workspace, "late-roster", BackendConnectionStatus.Connected("Iroh"), agents.value,
                ca.oculair.baken.ui.shell.conversations.TimelineConversationPreferences(ConversationManagementPrefs()),
                backend = { gateway }, open = { _, _, _ -> null }, close = {},
            )).owner
        }
        waitForIdle()
        assertEquals(emptyList(), reads, "unresolved roster membership must not widen the read")
        assertEquals(null, owner?.selectedTarget(), "loading rows cannot choose the workspace chat")
        assertEquals(agent, workspace.currentFocus.agentId)
        assertEquals(null, workspace.currentFocus.conversationId)
        runOnIdle { agents.value = listOf(Agent(agent, name = "Late agent")) }
        waitForIdle()
        assertEquals(listOf(agent), reads, "the focused visible agent must load after directory arrival")
        assertTrue(owner?.state?.value?.conversations?.any { it.id == archived.id } == true)
    }

    @Test
    fun messageQueryCarriesModeAndRolesAndTheAgentScope() {
        val asked = messageQueryFor(
            UnifiedSearchQuery(
                text = "hi",
                filterToAgent = true,
                message = MessageSearchSelection(MessageSearchMode.Semantic, setOf(MessageSearchRole.Tool)),
            ),
            sources,
        )
        val expected = MessageSearchQuery(
            "hi",
            "a-1",
            MessageSearchSelection(MessageSearchMode.Semantic, setOf(MessageSearchRole.Tool)),
        )
        assertEquals(expected, asked)
    }

    @Test
    fun blankOrOutOfScopeQueriesDoNotRun() {
        assertNull(messageQueryFor(UnifiedSearchQuery(""), sources))
        assertNull(messageQueryFor(UnifiedSearchQuery("hi", scopeId = UnifiedSearchKind.Agents.id), sources))
    }
}
