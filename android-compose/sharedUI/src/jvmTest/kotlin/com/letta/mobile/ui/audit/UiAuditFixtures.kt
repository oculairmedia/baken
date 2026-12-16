package com.letta.mobile.ui.audit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import com.letta.mobile.data.agenteditor.AgentCreated
import com.letta.mobile.data.notify.AttentionPrefs
import com.letta.mobile.data.notify.AttentionPrefsRepository
import com.letta.mobile.data.pairing.PairingFlow
import com.letta.mobile.data.pairing.QrEncoder
import com.letta.mobile.data.settings.NotificationSettings
import com.letta.mobile.ui.pairing.InstallAndPairBindings
import com.letta.mobile.data.agenteditor.AgentEditorBackend
import com.letta.mobile.data.agenteditor.AgentEditorController
import com.letta.mobile.data.agenteditor.AgentEditorMode
import com.letta.mobile.data.canvas.CanvasCreateOptions
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.CanvasSessionRegistry
import com.letta.mobile.data.canvas.InMemoryCanvasDocumentStore
import com.letta.mobile.data.canvas.library.CanvasBoardSessions
import com.letta.mobile.data.channel.ChannelDisplayItem
import com.letta.mobile.data.channel.ChannelDisplayStatus
import com.letta.mobile.data.channel.ChannelLibraryState
import com.letta.mobile.data.channel.ChannelsPageActions
import com.letta.mobile.data.channel.ChannelsPageReducer
import com.letta.mobile.data.channel.ChannelsPageState
import com.letta.mobile.data.chat.runtime.ChatConversationSummary
import com.letta.mobile.data.home.FleetAgentStat
import com.letta.mobile.data.home.FleetOverview
import com.letta.mobile.data.home.FleetRecentConversation
import com.letta.mobile.data.home.FleetSummary
import com.letta.mobile.data.home.HomePageReducer
import com.letta.mobile.data.home.HomePageState
import com.letta.mobile.data.home.HomeStats
import com.letta.mobile.data.memory.graph.MemoryPageState
import com.letta.mobile.data.memory.memfs.MemfsFile
import com.letta.mobile.data.memory.memfs.MemfsFileKind
import com.letta.mobile.data.memory.memfs.MemfsLoad
import com.letta.mobile.data.memory.memfs.MemfsPageState
import com.letta.mobile.data.model.Agent
import com.letta.mobile.data.model.AgentCreateParams
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.AgentSummary
import com.letta.mobile.data.model.AgentUpdateParams
import com.letta.mobile.data.model.BackendConnectionStatus
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.model.LlmModel
import com.letta.mobile.data.model.ProjectSummary
import com.letta.mobile.data.model.Run
import com.letta.mobile.data.model.Tool
import com.letta.mobile.data.model.ToolId
import com.letta.mobile.data.projects.ProjectsPageState
import com.letta.mobile.data.projects.key
import com.letta.mobile.data.repository.modelcontrol.ProviderManagementState
import com.letta.mobile.data.runs.RunMonitorState
import com.letta.mobile.data.schedules.CronTask
import com.letta.mobile.data.schedules.ScheduleClock
import com.letta.mobile.data.schedules.ScheduleLibraryState
import com.letta.mobile.data.settings.BackendConnectionTester
import com.letta.mobile.data.settings.ChatSettings
import com.letta.mobile.data.settings.SettingValue
import com.letta.mobile.data.settings.SettingsContribution
import com.letta.mobile.data.settings.SettingsGroup
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsSectionModel
import com.letta.mobile.data.settings.SettingsStatus
import com.letta.mobile.data.settings.SettingsTone
import com.letta.mobile.data.skills.Skill
import com.letta.mobile.data.templates.AgentTemplatesState
import com.letta.mobile.data.tools.ToolLibraryState
import com.letta.mobile.ui.canvas.LocalCanvasSessionRegistry
import com.letta.mobile.ui.canvas.boards.ProvideCanvasBoardSource
import com.letta.mobile.ui.memory.MemoryGraphRenderTest
import com.letta.mobile.ui.modelcontrol.ProviderFormActions
import com.letta.mobile.ui.modelcontrol.ProviderManagementActions
import com.letta.mobile.ui.modelcontrol.ProviderSettingsActions
import com.letta.mobile.ui.settings.BackendSettingsActions
import com.letta.mobile.ui.settings.SettingsPageServices
import com.letta.mobile.ui.settings.SettingsPageState
import com.letta.mobile.ui.shell.AgentEditorBinding
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageActions
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageInput
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageMapping
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageState
import com.letta.mobile.ui.shell.pages.home.HomeGreetingOptions
import com.letta.mobile.ui.shell.pages.home.HomePageOptions
import com.letta.mobile.ui.shell.pages.home.InertHomeCallbacks
import com.letta.mobile.ui.shell.pages.memory.MemoryWorkspaceBinding
import com.letta.mobile.ui.shell.pages.memory.MemoryWorkspaceView
import com.letta.mobile.ui.shell.pages.runs.RunsPageActions
import com.letta.mobile.ui.shell.pages.runs.RunsPageState
import com.letta.mobile.ui.shell.pages.schedules.SchedulesPageActions
import com.letta.mobile.ui.shell.pages.schedules.SchedulesPageOptions
import com.letta.mobile.ui.shell.pages.schedules.SchedulesPageState
import com.letta.mobile.ui.shell.pages.skills.SkillsPageActions
import com.letta.mobile.ui.shell.pages.skills.SkillsPageState
import com.letta.mobile.ui.shell.pages.templates.TemplatesPageActions
import com.letta.mobile.ui.shell.pages.projects.ProjectsPageActions
import com.letta.mobile.ui.shell.shellSettingsPage
import io.ak1.drawbox.domain.model.DrawingSerializer
import io.ak1.drawbox.domain.model.Element
import io.ak1.drawbox.domain.model.PayLoad
import io.ak1.drawbox.domain.model.ShapeType
import java.lang.reflect.Proxy
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone

/** The data every captured page is drawn with: one fixed moment, one small fleet. */
internal object UiAuditFixtures {
    private val now = Instant.parse("2026-10-28T14:20:00Z")

    // --- Home ---------------------------------------------------------------------------------

    val homeCallbacks = InertHomeCallbacks
    val homeOptions = HomePageOptions(greeting = HomeGreetingOptions(hour = 9))
    val homeEmpty = HomeStats(loading = false).let { HomePageReducer.withStats(HomePageState(), it) }
    val homeLoaded: HomePageState by lazy {
        val agents = listOf("Ada", "Planner", "Scout", "Archivist", "Courier").mapIndexed { index, name ->
            FleetAgentStat(
                agentId = "a-$index", name = name, model = "openai/gpt-5", conversationCount = 10 - index,
                lastActivity = now, running = index == 1, activityByDay = List(14) { it % 3 },
            )
        }
        val ages = listOf(4.minutes, 50.minutes, 3.hours, 26.hours, 3.days, 5.days)
        val titles = listOf(
            "Release train check-in",
            "Memory cleanup",
            "Fix the flaky login test",
            "Weekly report draft",
            "Reading list",
            "Trip planning",
        )
        val recent = titles.mapIndexed { index, title ->
            val at = now - ages[index]
            val agent = agents[index % agents.size]
            FleetRecentConversation("c-$index", agent.agentId, agent.name, title, "Last message preview for $title", at, at.toString())
        }
        val fleet = FleetOverview(FleetSummary(totalAgents = 5, totalConversations = 42, activeToday = 2, runningNow = 1), agents, recent)
        val withPins = HomePageReducer.withPins(
            HomePageReducer.withFleet(HomePageState(), fleet),
            listOf("shortcut:SCHEDULES", "agent:a-2"),
        )
        HomePageReducer.withStats(withPins, HomeStats(loading = false, toolCount = 14, blockCount = 1441))
    }

    // --- Conversations ------------------------------------------------------------------------

    val conversationsActions = ConversationsPageActions()
    val conversationsNoAgents = ConversationsPageState(noAgents = true)
    val conversationsLoaded: ConversationsPageState by lazy {
        val rows = listOf(
            Triple("Release train check-in", "Ada", 4.minutes),
            Triple("Memory cleanup", "Ada", 50.minutes),
            Triple("Weekly report draft", "Planner", 26.hours),
            Triple("Scout the competitor launch", "Scout", 3.days),
        ).mapIndexed { index, (title, agent, age) ->
            ChatConversationSummary(
                id = "c$index", title = title, agentName = agent, updatedAtLabel = (now - age).toString(),
                lastMessagePreview = "Last message preview for $title", agentId = "agent-$agent",
            )
        }
        ConversationsPageMapping.state(ConversationsPageInput(conversations = rows, pinnedIds = setOf("c0")), now)
    }

    // --- Memory -------------------------------------------------------------------------------

    fun memory(view: MemoryWorkspaceView, loaded: Boolean): MemoryWorkspaceBinding {
        val graph = MemoryGraphRenderTest()
        return MemoryWorkspaceBinding(
            memory = if (loaded) graph.pageState(MemoryGraphRenderTest.HUMAN_BLOCK) else MemoryPageState(),
            memoryActions = graph.actions(),
            files = if (loaded) memfsLoaded else MemfsPageState(),
            filesActions = inert(),
            onFilesAgentChange = {},
            view = view,
            onViewChange = {},
        )
    }

    private val memfsLoaded = MemfsPageState(
        agentId = "agent-a",
        load = MemfsLoad.Loaded,
        files = listOf("system/persona.md", "system/human.md", "reference/pm/checkpoint.md", "reference/pm/routing.md").map { path ->
            MemfsFile(path, isSystem = path.startsWith("system/"), description = null, sizeBytes = 2_048, kind = MemfsFileKind.Markdown)
        },
    )

    // --- Schedules, channels, skills ----------------------------------------------------------

    val schedulesActions = SchedulesPageActions()
    val schedulesOptions = SchedulesPageOptions(fixedClock = ScheduleClock(now, TimeZone.of("America/New_York")))
    val schedulesEmpty = SchedulesPageState(library = ScheduleLibraryState(isLoading = false), canCreate = true)
    val schedulesLoaded = SchedulesPageState(
        library = ScheduleLibraryState(
            isLoading = false,
            agents = listOf(AgentSummary(id = AgentId("agent-a"), name = "Ada"), AgentSummary(id = AgentId("agent-b"), name = "Planner")),
            selectedAgentId = "agent-a",
        ),
        crons = listOf(
            CronTask(
                "c1",
                "agent-a",
                name = "Morning standup",
                cron = "0 9 * * 1-5",
                recurring = true,
                timezone = "America/New_York",
                lastFiredAt = "2026-10-28T13:00:00Z",
            ),
            CronTask(
                "c2",
                "agent-a",
                name = "Release train check-in",
                cron = "0 15 * * 1-5",
                recurring = true,
                timezone = "America/New_York",
            ),
            CronTask(
                "c3",
                "agent-b",
                name = "Weekly report",
                cron = "0 16 * * 5",
                recurring = true,
                timezone = "America/New_York",
                status = "paused",
            ),
        ),
        // Opened from Ada's panel, as the shell opens it.
        focusedAgentId = "agent-a",
        canCreate = true,
    )

    val channelsActions: ChannelsPageActions = inert()
    val channelsEmpty = ChannelsPageState()
    val channelsLoaded = ChannelsPageReducer.withLibrary(
        ChannelsPageState(),
        ChannelLibraryState(
            listOf(
                ChannelDisplayItem(
                    "iroh",
                    "Iroh backend",
                    "Connected via iroh",
                    "Connected to server s1 using iroh",
                    listOf("Connected", "iroh"),
                    ChannelDisplayStatus.Connected,
                ),
                ChannelDisplayItem(
                    "ws",
                    "WebSocket backend",
                    "Reconnecting",
                    "Transport lost; reconnecting",
                    listOf("Reconnecting", "Stale"),
                    ChannelDisplayStatus.Reconnecting,
                ),
            ),
        ),
    )

    val skillsActions = SkillsPageActions()
    val skillsEmpty = SkillsPageState(tools = ToolLibraryState(isLoading = false, hasMorePages = false))
    val skillsLoaded = SkillsPageState(
        skills = listOf(
            Skill(name = "github", description = "Work with GitHub issues and PRs"),
            Skill(name = "notion", description = "Read and write Notion pages", source = "global", controllable = true),
            Skill(name = "calendar", description = "Read and schedule calendar events"),
        ),
        installedSkillNames = setOf("notion"),
        canManageSkills = true,
        focusedAgentName = "Ada",
        tools = ToolLibraryState(
            tools = listOf(
                Tool(id = ToolId("tool-git"), name = "git_status", description = "Show the working tree status", toolType = "custom"),
                Tool(id = ToolId("tool-mail"), name = "send_email", description = "Send an email"),
            ),
            isLoading = false,
            hasMorePages = false,
        ),
    )

    // --- Agent editor -------------------------------------------------------------------------

    private val search = Tool(id = ToolId("t-search"), name = "web_search")
    private val ada = Agent(
        id = AgentId("a-1"),
        name = "Ada",
        model = "openai/gpt-5",
        system = "You are Ada, the release manager.",
        tools = persistentListOf(search),
    )

    val agentEditor = AgentEditorBinding(controller = { agentId ->
        val scope = rememberCoroutineScope()
        remember(agentId) { AgentEditorController(EditorBackend(ada, listOf(search)), scope, AgentEditorMode.of(agentId)) }
    })

    private class EditorBackend(agent: Agent, toolList: List<Tool>) : AgentEditorBackend {
        override val agents = MutableStateFlow(listOf(agent))
        override val models = MutableStateFlow(listOf(LlmModel(id = "m", handle = "openai/gpt-5", displayNameOverride = "GPT-5")))
        override val tools = MutableStateFlow(toolList)
        override val modelsUnavailable = MutableStateFlow<String?>(null)
        private val byId = mapOf(agent.id.value to agent)
        override suspend fun load(agentId: AgentId): Agent = byId.getValue(agentId.value)
        override suspend fun refreshCatalogs() = Unit
        override suspend fun create(params: AgentCreateParams) = AgentCreated("a-new")
        override suspend fun update(agentId: AgentId, params: AgentUpdateParams) = Unit
        override suspend fun attachTool(agentId: AgentId, toolId: ToolId) = Unit
        override suspend fun detachTool(agentId: AgentId, toolId: ToolId) = Unit
        override suspend fun delete(agentId: AgentId) = Unit
    }

    // --- Settings -----------------------------------------------------------------------------

    private val config = LettaConfig(
        id = "default",
        mode = LettaConfig.Mode.SELF_HOSTED,
        serverUrl = "wss://studio.local:4500",
        accessToken = "token",
    )
    private val contributions = listOf(
        SettingsContribution(
            SettingsGroup.About,
            SettingsSectionModel("about", "About", listOf(SettingsRow.Info("version", "Version", "0.34.8"))),
        ),
        SettingsContribution(
            SettingsGroup.Developer,
            SettingsSectionModel("developer", "Developer", listOf(SettingsRow.Info("build", "Build", "debug"))),
        ),
    )

    val settingsLoaded = shellSettingsPage(
        SettingsPageState(config, BackendConnectionStatus.Connected("Iroh")),
        SettingsPageServices(
            backend = BackendSettingsActions(
                onConfigSaved = {},
                onIrohIdentityReset = {},
                testConnection = BackendConnectionTester { _, _ -> SettingsStatus("Connected: letta-code 0.34.8", SettingsTone.Positive) },
            ),
            chat = ChatSettings(openChatsOnCanvas = SettingValue(MutableStateFlow(false)) {}),
            notifications = NotificationSettings(object : AttentionPrefsRepository {
                override val prefs = MutableStateFlow(AttentionPrefs())
                override fun setAgentMuted(agentId: String, muted: Boolean) = error("Read-only audit")
                override fun setApprovalNotificationsEnabled(enabled: Boolean) = error("Read-only audit")
            }),
            pairing = InstallAndPairBindings(
                joinFlow = {
                    PairingFlow(
                        redeemer = { _, _ -> error("Read-only audit") },
                        store = {},
                        deviceName = "Audit device",
                        nowMs = { 0L },
                    )
                },
                qrEncoder = QrEncoder { error("Read-only audit") },
                rpc = null,
                agents = emptyList(),
                onOpenChat = {},
                nowMs = { 0L },
            ),
            onOpenProviders = {},
            contributions = contributions,
        ),
    )

    val settingsUnconfigured = shellSettingsPage(
        SettingsPageState(config.copy(serverUrl = "", accessToken = null), BackendConnectionStatus.Unconfigured),
        SettingsPageServices(backend = BackendSettingsActions(onConfigSaved = {})),
    )

    // --- Admin pages --------------------------------------------------------------------------

    val providersEmpty = ProviderManagementState()
    val providerActions = ProviderSettingsActions(
        management = ProviderManagementActions(
            onRefresh = {}, onQueryChange = {}, onFilterChange = {}, onToggleExpanded = {}, onExposedChange = {},
            onProviderExposedChange = { _, _ -> }, onConnect = {}, onDisconnect = {},
            form = ProviderFormActions(onChange = {}, onSubmit = {}, onDismiss = {}),
            onConfirmDisconnect = {}, onDismissDisconnect = {},
        ),
        onOpenSignIn = {}, onCheckSignIn = {}, onDismissSignIn = {}, onEdit = {},
    )

    val runsActions = RunsPageActions()
    val runsEmpty = RunsPageState(RunMonitorState(loading = false))
    val runsLoaded = RunsPageState(
        RunMonitorState(
            runs = listOf(
                Run(id = "run-1", agentId = "agent-a", conversationId = "conv-1", status = "running"),
                Run(id = "run-2", agentId = "agent-b", status = "failed", stopReason = "error"),
                Run(id = "run-3", agentId = "agent-a", conversationId = "conv-2", status = "completed"),
            ),
            loading = false,
        ),
        agentNames = mapOf("agent-a" to "Ada", "agent-b" to "Planner"),
        canManageRuns = true,
    )

    val templatesActions = TemplatesPageActions()
    val templatesLoaded = AgentTemplatesState()
    val templatesEmpty = AgentTemplatesState(templates = emptyList())

    val projectsActions = ProjectsPageActions()
    val projectsEmpty = ProjectsPageState(loading = false)
    val projectsLoaded: ProjectsPageState by lazy {
        val alpha = ProjectSummary(
            identifier = "letta-mobile",
            name = "Letta mobile",
            filesystemPath = "/src/letta-mobile",
            lettaAgentId = AgentId("agent-a"),
        )
        val beta = ProjectSummary(identifier = "voice-server", name = "Voice server", filesystemPath = "/src/voice-server")
        ProjectsPageState(projects = listOf(alpha, beta), loading = false, pinned = setOf(beta.key))
    }

    /** An interface whose every call does nothing (the capture never acts). */
    private inline fun <reified T : Any> inert(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> T::class.java.simpleName
                else -> null
            }
        } as T
}

/** A seeded library board, registered so the canvas lane can mount it, handed to [content]. */
@Composable
internal fun UiAuditBoard(content: @Composable (AuditBoard) -> Unit) {
    val board = remember { AuditBoard() }
    CompositionLocalProvider(LocalCanvasSessionRegistry provides board.registry) {
        ProvideCanvasBoardSource(board.boards) { content(board) }
    }
}

internal class AuditBoard {
    val id = CanvasId("board-roadmap")
    val session: CanvasSession by lazy { runBlocking { boards.acquire(id) }!! }
    val store = InMemoryCanvasDocumentStore()
    val registry = CanvasSessionRegistry()
    val boards = CanvasBoardSessions(store, live = registry)

    init {
        runBlocking {
            val drawing = PayLoad(
                Color.White,
                listOf(
                    Element.Shape(
                        id = "q1", shapeType = ShapeType.RECTANGLE, points = listOf(Offset(40f, 40f), Offset(320f, 200f)),
                        strokeColor = Color.Blue, strokeWidth = 2f, text = "Q1: ship the native desktop",
                    ),
                    Element.Shape(
                        id = "q2", shapeType = ShapeType.RECTANGLE, points = listOf(Offset(380f, 40f), Offset(660f, 200f)),
                        strokeColor = Color.Blue, strokeWidth = 2f, text = "Q2: every client is a node",
                    ),
                ),
            )
            CanvasSession.create(
                store,
                CanvasCreateOptions(canvasId = id, title = "Roadmap board", initialSceneJson = DrawingSerializer.serialize(drawing)),
            )
        }
    }
}
