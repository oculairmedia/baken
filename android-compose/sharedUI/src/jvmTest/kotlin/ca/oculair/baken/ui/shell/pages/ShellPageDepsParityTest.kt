@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.pages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.home.FleetOverview
import ca.oculair.baken.data.home.FleetRecentConversation
import ca.oculair.baken.data.home.FleetSummary
import ca.oculair.baken.data.home.HomeShortcut
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageTags
import ca.oculair.baken.ui.shell.pages.home.HomePageTags
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.backend.SessionPlatform
import ca.oculair.baken.data.model.AgentSummary
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.repository.api.IScheduleRepository
import ca.oculair.baken.data.schedules.ScheduleLibraryController
import ca.oculair.baken.data.schedules.fleet.ScheduleFleetController
import ca.oculair.baken.data.schedules.fleet.ScheduleFleetPolicy
import ca.oculair.baken.data.schedules.fleet.ScheduleFleetSources
import ca.oculair.baken.data.skills.Skill
import ca.oculair.baken.data.skills.SkillsApi
import ca.oculair.baken.data.skills.SkillsCatalogController
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageTags
import ca.oculair.baken.data.shell.CurrentFocus
import ca.oculair.baken.data.shell.CurrentFocusChatMode
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.shell.ShellPage
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPageTags
import java.lang.reflect.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import ca.oculair.baken.data.memory.memfs.AppServerMemfsSource
import ca.oculair.baken.data.memory.memfs.MemfsPageController
import ca.oculair.baken.data.memory.memfs.MemfsNavigation
import ca.oculair.baken.data.memory.memfs.MemfsSource
import ca.oculair.baken.data.memory.memfs.MemfsListing
import ca.oculair.baken.data.memory.memfs.MemfsFile
import ca.oculair.baken.data.memory.memfs.MemfsFileKind
import ca.oculair.baken.data.memory.memfs.MemfsFileRef
import ca.oculair.baken.data.memory.MemoryParitySource
import ca.oculair.baken.data.memory.MemoryParityState
import ca.oculair.baken.data.memory.MemoryParityControllerState
import ca.oculair.baken.data.memory.MemoryParityAgentOption
import ca.oculair.baken.data.memory.graph.MemoryPageController
import ca.oculair.baken.data.memory.graph.MemoryPageState
import ca.oculair.baken.data.memory.graph.MemoryPageActions
import ca.oculair.baken.data.memory.memfs.MemfsPageState
import ca.oculair.baken.data.memory.memfs.MemfsPageActions
import ca.oculair.baken.data.memory.graph.MemoryBlockContentPort
import ca.oculair.baken.ui.shell.pages.memfs.MemfsPageTags
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspaceTags
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspaceView
import ca.oculair.baken.data.chat.tools.ToolPreviewTarget
import ca.oculair.baken.data.model.UiToolCall
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.desktopshell.ConversationTabsState
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ModelControlSession
import ca.oculair.baken.data.session.graph.HostAppServerClients
import ca.oculair.baken.data.session.graph.HostSessionBinding
import ca.oculair.baken.data.session.graph.HostSessionGraphFactory
import ca.oculair.baken.data.session.graph.HostSessionGraphProvider
import ca.oculair.baken.data.shell.ShellChatPort
import ca.oculair.baken.data.shell.ShellConversationRef
import ca.oculair.baken.data.shell.ShellPageKind
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.objectverbs.binding.withDevicePins
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.pages.plugins.PluginsPageBinding
import ca.oculair.baken.ui.shell.pages.plugins.shellPluginsPage
import ca.oculair.baken.data.plugin.catalog.UnavailablePluginCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * letta-mobile-ckmub.17.5 acceptance 1: over an Iroh session, the desktop and the browser register the
 * same shell pages, because both build them with [shellPageDeps] over the shared session graph.
 */
class ShellPageDepsParityTest {
    private val iroh = LettaConfig(id = "iroh", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "iroh://node@relay")

    @Test
    fun desktopAndWebRegisterTheSamePagesForAnIrohSession() = runTest {
        val desktop = registeredFor(SessionPlatform.DESKTOP, backgroundScope)
        val web = registeredFor(SessionPlatform.WEB, backgroundScope)

        assertEquals(desktop, web)
        assertEquals(EVERY_PAGE, desktop)
    }

    @Test
    fun schedulesWithNoAgentStartOnAllAgentsWithoutMovingFocus() = runComposeUiTest {
        val binding = HostSessionBinding(
            platform = SessionPlatform.DESKTOP, config = iroh, appServerClients = HostAppServerClients { null },
        )
        val provider = HostSessionGraphProvider(HostSessionGraphFactory { binding }, SessionPlatform.DESKTOP)
        val graph = provider.current
        val settings = InMemorySecureSettingsStore().withDevicePins()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val agentRepository = Proxy.newProxyInstance(
            IAgentRepository::class.java.classLoader, arrayOf(IAgentRepository::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "listAgentSummaries" -> listOf(AgentSummary(AgentId("a1"), "One"), AgentSummary(AgentId("a2"), "Two"))
                else -> error("unexpected agent call: ${method.name}")
            }
        } as IAgentRepository
        val scheduleRepository = Proxy.newProxyInstance(
            IScheduleRepository::class.java.classLoader, arrayOf(IScheduleRepository::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "refreshSchedules" -> Unit
                "getSchedules" -> flowOf(emptyList<ca.oculair.baken.data.model.ScheduledMessage>())
                else -> error("unexpected schedule call: ${method.name}")
            }
        } as IScheduleRepository
        val schedules = ScheduleLibraryController(agentRepository, scheduleRepository, scope)
        val fleet = ScheduleFleetController(ScheduleFleetSources(agentRepository, scheduleRepository), ScheduleFleetPolicy(), scope)
        fleet.refresh()
        val controllers = ShellLibraryControllers(
            memory = ShellLibraryFactory.memory(provider, scope), schedules = schedules,
            channels = ShellLibraryFactory.channels(provider, scope), tools = ShellLibraryFactory.tools(graph, scope),
            skills = ShellLibraryFactory.skills(graph, scope), home = ShellLibraryFactory.home(provider, settings, scope),
            memfs = MemfsPageController(AppServerMemfsSource({ error("no session") }, emptyFlow(), { it }), scope),
            scheduleFleet = fleet,
        )
        val workspace = ShellWorkspaceState()
        workspace.selectFocus(CurrentFocus(pageRoute = "schedules"))
        val shellHost = host(settings, workspace, ShellPageFocus(AgentId("a1"), "One"))
        val deps = shellPageDeps(graph, controllers, shellHost)
        setContent {
            MaterialTheme { ProvideLettaHost(LettaHost.Pointer) { ShellPage(ShellDestination.Schedules(), deps) } }
        }
        onNodeWithTag(SchedulesPageTags.ALL_AGENTS).assertIsOn().assertIsNotEnabled()
        assertEquals(null, fleet.state.value.agentFilter)
        assertEquals(null, workspace.currentFocus.agentId)
        scope.cancel()
        graph.close()
    }

    @Test
    fun memoryPickerHoldsFocusUntilDirtyFileIsDiscarded() = runComposeUiTest {
        val binding = HostSessionBinding(
            platform = SessionPlatform.DESKTOP, config = iroh, appServerClients = HostAppServerClients { null },
        )
        val provider = HostSessionGraphProvider(HostSessionGraphFactory { binding }, SessionPlatform.DESKTOP)
        val graph = provider.current
        val settings = InMemorySecureSettingsStore().withDevicePins()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val source = twoAgentMemorySource()
        val memory = MemoryPageController(source, memoryBlocks(), scope, layoutDispatcher = Dispatchers.Unconfined)
        memory.start()
        val memfs = MemfsPageController(memfsSource(), scope)
        memfs.selectAgent("a1")
        memfs.openFile("system/persona.md")
        memfs.editDraft("Unsaved")
        val controllers = ShellLibraryControllers(
            memory = memory, schedules = ShellLibraryFactory.schedules(graph, scope),
            channels = ShellLibraryFactory.channels(provider, scope), tools = ShellLibraryFactory.tools(graph, scope),
            skills = ShellLibraryFactory.skills(graph, scope), home = ShellLibraryFactory.home(provider, settings, scope), memfs = memfs,
            scheduleFleet = ShellLibraryFactory.scheduleFleet(graph, scope),
        )
        val workspace = ShellWorkspaceState().apply {
            selectFocus(CurrentFocus("memory", AgentId("a1"), ConversationId("old-chat"), CurrentFocusChatMode.Exact))
            tabs = ConversationTabsState(listOf("old-chat", "new-chat"))
        }
        val chat = object : ShellChatPort by NoChat {
            var selected: ConversationId? = ConversationId("old-chat")
            override val selectedConversation: ConversationId? get() = selected
            override fun conversations() = listOf(ShellConversationRef(ConversationId("new-chat"), AgentId("a2"), "2026-01-01"))
            override fun selectConversation(conversation: ConversationId) { selected = conversation }
        }
        val pageHost = host(settings, workspace, ShellPageFocus(AgentId("a1"), "Ada"), chat)
        val deps = shellPageDeps(graph, controllers, pageHost)
        setContent { MaterialTheme { ProvideLettaHost(LettaHost.Pointer) { ShellPage(ShellDestination.Memory(), deps) } } }
        onNodeWithTag("memory_agent_picker").assertDoesNotExist()
        pageHost.navigator.closeConversationTab(ConversationId("old-chat"))
        waitForIdle()
        assertEquals(AgentId("a1"), workspace.currentFocus.agentId)
        assertEquals("a1", source.state.value.memory.selectedAgentId)
        assertEquals("a1", memfs.state.value.agentId)
        assertEquals(ConversationId("old-chat"), chat.selected)
        assertEquals(MemfsNavigation.SwitchAgent("a2"), memfs.state.value.pendingNavigation)
        assertEquals(listOf("old-chat", "new-chat"), workspace.tabs.openConversationIds)
        onNodeWithTag(MemfsPageTags.DISCARD_CANCEL).performClick()
        assertEquals(AgentId("a1"), workspace.currentFocus.agentId)
        assertEquals(ConversationId("old-chat"), chat.selected)
        assertEquals(listOf("old-chat", "new-chat"), workspace.tabs.openConversationIds)
        assertEquals("Unsaved", memfs.state.value.editor?.draft)
        onNodeWithTag(MemoryWorkspaceTags.view(MemoryWorkspaceView.Blocks)).performClick()
        pageHost.navigator.closeConversationTab(ConversationId("old-chat"))
        onNodeWithTag(MemfsPageTags.DISCARD_CONFIRM).performClick()
        assertEquals(AgentId("a2"), workspace.currentFocus.agentId)
        assertEquals(ConversationId("new-chat"), chat.selected)
        assertEquals(listOf("new-chat"), workspace.tabs.openConversationIds)
        onNodeWithTag(MemoryWorkspaceTags.view(MemoryWorkspaceView.Blocks)).performClick()
        onNodeWithText("Ada").assertDoesNotExist()
        scope.cancel()
        graph.close()
    }

    @Test
    fun memoryPreviewDoesNotUseAnOldAgentWhenFocusIsEmpty() {
        val calls = mutableListOf<String>()
        val memoryActions = Proxy.newProxyInstance(
            MemoryPageActions::class.java.classLoader, arrayOf(MemoryPageActions::class.java),
        ) { _, method, _ ->
            calls += method.name
            null
        } as MemoryPageActions
        val fileActions = Proxy.newProxyInstance(
            MemfsPageActions::class.java.classLoader, arrayOf(MemfsPageActions::class.java),
        ) { _, method, _ ->
            calls += method.name
            null
        } as MemfsPageActions
        val sources = ShellMemorySources(
            memory = MutableStateFlow(MemoryPageState(
                parity = MemoryParityControllerState(memory = MemoryParityState(selectedAgentId = "a1")),
            )),
            memoryActions = memoryActions,
            files = MutableStateFlow(MemfsPageState(agentId = "a1")),
            filesActions = fileActions,
            selectFilesAgent = { calls += "selectFilesAgent" },
        )
        val preview = ShellMemoryPreview(sources) { null }
        val step = UiToolCall(name = "memory", arguments = "{}", result = "OK", status = "success", toolCallId = "call")
        preview.open(ToolPreviewTarget.Memory("system/persona.md"), step)
        val emptyFocusTarget = preview.openTarget
        val emptyFocusCalls = calls.toList()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val files = MemfsPageController(memfsSource(), scope)
        files.selectAgent("a1")
        files.openFile("system/persona.md")
        files.editDraft("Unsaved")
        val guarded = ShellMemoryPreview(ShellMemorySources(
            memory = sources.memory,
            memoryActions = memoryActions,
            files = files.state,
            filesActions = files,
            selectFilesAgent = { files.selectAgent(it?.value) },
        )) { AgentId("a2") }
        guarded.open(ToolPreviewTarget.Memory("system/human.md"), step)
        val pending = files.state.value.pendingNavigation
        scope.cancel()
        assertEquals(
            listOf(null, emptyList<String>(), MemfsNavigation.SwitchAgent("a2")),
            listOf(emptyFocusTarget, emptyFocusCalls, pending),
        )
    }

    @Test
    fun skillsForThePreviousAgentCannotBeChangedAfterFocusMoves() = runComposeUiTest {
        val binding = HostSessionBinding(
            platform = SessionPlatform.DESKTOP, config = iroh, appServerClients = HostAppServerClients { null },
        )
        val provider = HostSessionGraphProvider(HostSessionGraphFactory { binding }, SessionPlatform.DESKTOP)
        val graph = provider.current
        val settings = InMemorySecureSettingsStore().withDevicePins()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val api = object : SkillsApi {
            override suspend fun listSkills() = listOf(Skill("github", controllable = true))
            override suspend fun listAgentSkills(agentId: String): List<Skill> {
                check(agentId.isNotBlank())
                return listOf(Skill("github", controllable = true))
            }
            override suspend fun installSkill(agentId: String, skillName: String) = error("unexpected install")
            override suspend fun uninstallSkill(agentId: String, skillName: String) = error("unexpected uninstall")
        }
        val skills = SkillsCatalogController(api, scope).apply { reload("a1") }
        val controllers = ShellLibraryControllers(
            memory = ShellLibraryFactory.memory(provider, scope), schedules = ShellLibraryFactory.schedules(graph, scope),
            channels = ShellLibraryFactory.channels(provider, scope), tools = ShellLibraryFactory.tools(graph, scope),
            skills = skills, home = ShellLibraryFactory.home(provider, settings, scope),
            memfs = MemfsPageController(AppServerMemfsSource({ error("no session") }, emptyFlow(), { it }), scope),
            scheduleFleet = ShellLibraryFactory.scheduleFleet(graph, scope),
        )
        val workspace = ShellWorkspaceState().apply { selectFocus(CurrentFocus(pageRoute = "skills", agentId = AgentId("a2"))) }
        val deps = shellPageDeps(graph, controllers, host(settings, workspace, ShellPageFocus(AgentId("a2"), "Bo")))
        setContent { MaterialTheme { ProvideLettaHost(LettaHost.Pointer) { ShellPage(ShellDestination.Skills(), deps) } } }
        onNodeWithTag(SkillsPageTags.skillToggle("github")).assertIsNotEnabled()
        scope.cancel()
        graph.close()
    }

    private fun memoryBlocks(): MemoryBlockContentPort = Proxy.newProxyInstance(
        MemoryBlockContentPort::class.java.classLoader, arrayOf(MemoryBlockContentPort::class.java),
    ) { _, method, _ ->
        if (method.name == "canWrite") false else error("unexpected block call: ${method.name}")
    } as MemoryBlockContentPort

    private fun memfsSource(): MemfsSource = Proxy.newProxyInstance(
        MemfsSource::class.java.classLoader, arrayOf(MemfsSource::class.java),
    ) { _, method, args ->
        when (method.name) {
            "list" -> {
                check(args[0] == "a1" || args[0] == "a2")
                MemfsListing(true, listOf(MemfsFile("system/persona.md", true, null, 8, MemfsFileKind.Markdown)))
            }
            "read" -> {
                check(args[0] == MemfsFileRef("a1", "system/persona.md"))
                "Original"
            }
            "getUpdates" -> emptyFlow<ca.oculair.baken.data.memory.memfs.MemfsUpdate>()
            else -> error("unexpected file call: ${method.name}")
        }
    } as MemfsSource

    @Test
    fun homeSeeAllOpensFleetConversationsAndSelectingARowOpensChat() = runComposeUiTest {
        val platform = SessionPlatform.DESKTOP
        val binding = HostSessionBinding(platform = platform, config = iroh, appServerClients = HostAppServerClients { null })
        val provider = HostSessionGraphProvider(HostSessionGraphFactory { binding }, platform)
        val graph = provider.current
        val settings = InMemorySecureSettingsStore().withDevicePins()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controllers = ShellLibraryControllers(
            memory = ShellLibraryFactory.memory(provider, scope),
            schedules = ShellLibraryFactory.schedules(graph, scope),
            channels = ShellLibraryFactory.channels(provider, scope),
            tools = ShellLibraryFactory.tools(graph, scope),
            skills = ShellLibraryFactory.skills(graph, scope),
            home = ShellLibraryFactory.home(provider, settings, scope),
            memfs = MemfsPageController(AppServerMemfsSource({ error("no session") }, emptyFlow(), { it }), scope),
            scheduleFleet = ShellLibraryFactory.scheduleFleet(graph, scope),
        )
        val workspace = ShellWorkspaceState().apply { bindSource("test", 1) }
        val conversation = ConversationId("c-fleet")
        val agent = AgentId("a-fleet")
        var selected: ConversationId? = null
        val chat = object : ShellChatPort by NoChat {
            override fun conversations() = listOf(ShellConversationRef(conversation, agent, "Queued"))
            override fun selectConversation(conversation: ConversationId) { selected = conversation }
        }
        controllers.home.updateFleet(FleetOverview(
            summary = FleetSummary(totalAgents = 1, totalConversations = 20),
            recent = listOf(FleetRecentConversation(conversation.value, agent.value, "Scout", "Fleet chat", "", null, "Queued")),
        ))
        val deps = shellPageDeps(graph, controllers, host(settings, workspace, chatPort = chat, connected = true))
        try {
            setContent {
                MaterialTheme { ProvideLettaHost(LettaHost.Pointer) {
                    ShellPage(workspace.destination, deps, Modifier.size(720.dp, 768.dp))
                } }
            }
            onNodeWithTag(HomePageTags.seeAll(HomeShortcut.CONVERSATIONS)).performScrollTo().performClick()
            runOnIdle { assertEquals(ShellDestination.Chat(), workspace.destination) }
            onNodeWithTag(ConversationsPageTags.PAGE).assertExists()
            onNodeWithTag("waiting").assertDoesNotExist()
            onNodeWithText("Fleet chat").performClick()
            runOnIdle {
                assertEquals(conversation, selected)
                assertEquals(ShellDestination.Chat(agent.value, conversation.value), workspace.destination)
            }
        } finally {
            scope.cancel()
            graph.close()
        }
    }

    private fun registeredFor(platform: SessionPlatform, scope: CoroutineScope): Set<ShellPageKind> {
        val binding = HostSessionBinding(platform = platform, config = iroh, appServerClients = HostAppServerClients { null })
        val provider = HostSessionGraphProvider(HostSessionGraphFactory { binding }, platform)
        val graph = provider.current
        val settings = InMemorySecureSettingsStore().withDevicePins()
        val controllers = ShellLibraryControllers(
            memory = ShellLibraryFactory.memory(provider, scope),
            schedules = ShellLibraryFactory.schedules(graph, scope),
            channels = ShellLibraryFactory.channels(provider, scope),
            tools = ShellLibraryFactory.tools(graph, scope),
            skills = ShellLibraryFactory.skills(graph, scope),
            home = ShellLibraryFactory.home(provider, settings, scope),
            memfs = MemfsPageController(AppServerMemfsSource({ error("no session") }, emptyFlow(), { it }), scope),
            scheduleFleet = ShellLibraryFactory.scheduleFleet(graph, scope),
        )
        val registered = shellPageDeps(graph, controllers, host(settings)).registered
        graph.close()
        return registered
    }

    private fun host(
        settings: SecureSettingsStore,
        workspace: ShellWorkspaceState = ShellWorkspaceState(),
        focus: ShellPageFocus = ShellPageFocus(agentId = null, agentName = null),
        chatPort: ShellChatPort = NoChat,
        connected: Boolean = false,
    ) = ShellPageHost(
        navigator = ShellWorkspaceNavigator(workspace, chatPort),
        focus = focus,
        pages = ShellHostPages(
            chat = if (connected) null else ShellPageContent { _, _ -> },
            connected = connected,
            fallback = ShellPageContent { _, modifier -> Box(modifier.testTag("waiting")) },
            settings = ShellPageContent { _, _ -> },
            plugins = shellPluginsPage(PluginsPageBinding(UnavailablePluginCatalog())),
        ),
        home = ShellHomeHost(),
        agentEditor = ShellAgentEditorHost(),
        modelControl = ModelControlSession(AdminRpcInvoker { _, _ -> null }, oauthHttp = null),
        settings = settings,
    )

    private object NoChat : ShellChatPort {
        override fun conversations(): List<ShellConversationRef> = emptyList()

        override val selectedConversation: ConversationId? = null

        override fun selectConversation(conversation: ConversationId) = Unit

        override fun createConversationForAgent(agent: AgentId, onCreated: (ConversationId) -> Unit) = Unit

        override fun startNewChat(agent: AgentId?) = Unit

        override fun send(conversation: ConversationId, text: String) = Unit

        override fun stageComposerText(text: String) = Unit
    }

    private companion object {
        val EVERY_PAGE = setOf(
            ShellPageKind.Home,
            ShellPageKind.Chat,
            ShellPageKind.Canvas,
            ShellPageKind.Memory,
            ShellPageKind.Schedules,
            ShellPageKind.Channels,
            ShellPageKind.Skills,
            ShellPageKind.Settings,
            ShellPageKind.Overview,
            ShellPageKind.AgentEditor,
            ShellPageKind.Providers,
            ShellPageKind.Runs,
            ShellPageKind.Templates,
            ShellPageKind.Projects,
            ShellPageKind.Plugins,
        )
    }

    /** A memory source showing Ada (a1) selected, with Bo (a2) also listed; selecting an agent updates the selection. */
    private fun twoAgentMemorySource() = object : MemoryParitySource {
        override val state = MutableStateFlow(MemoryParityControllerState(
            memory = MemoryParityState(selectedAgentId = "a1", selectedAgentName = "Ada"),
            agents = listOf(MemoryParityAgentOption("a1", "Ada"), MemoryParityAgentOption("a2", "Bo")),
        ))
        override fun start() = Unit
        override fun reload() = Unit
        override fun selectAgent(agentId: String) {
            state.value = state.value.copy(memory = state.value.memory.copy(selectedAgentId = agentId))
        }
        override fun selectFleet() = Unit
        override fun close() = Unit
    }
}
