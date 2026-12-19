package ca.oculair.baken.ui.audit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import ca.oculair.baken.data.agenteditor.AgentCreated
import ca.oculair.baken.data.notify.AttentionPrefs
import ca.oculair.baken.data.notify.AttentionPrefsRepository
import ca.oculair.baken.data.pairing.PairingFlow
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.settings.NotificationSettings
import ca.oculair.baken.ui.pairing.InstallAndPairBindings
import ca.oculair.baken.data.agenteditor.AgentEditorBackend
import ca.oculair.baken.data.agenteditor.AgentEditorController
import ca.oculair.baken.data.agenteditor.AgentEditorMode
import ca.oculair.baken.data.canvas.CanvasCreateOptions
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.CanvasSessionRegistry
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import ca.oculair.baken.data.canvas.library.CanvasBoardSessions
import ca.oculair.baken.data.channel.ChannelDisplayItem
import ca.oculair.baken.data.channel.ChannelDisplayStatus
import ca.oculair.baken.data.channel.ChannelLibraryState
import ca.oculair.baken.data.channel.ChannelsPageActions
import ca.oculair.baken.data.channel.ChannelsPageReducer
import ca.oculair.baken.data.channel.ChannelsPageState
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.home.FleetAgentStat
import ca.oculair.baken.data.home.FleetOverview
import ca.oculair.baken.data.home.FleetRecentConversation
import ca.oculair.baken.data.home.FleetSummary
import ca.oculair.baken.data.home.HomePageReducer
import ca.oculair.baken.data.home.HomePageState
import ca.oculair.baken.data.home.HomeStats
import ca.oculair.baken.data.memory.graph.MemoryPageState
import ca.oculair.baken.data.memory.memfs.MemfsFile
import ca.oculair.baken.data.memory.memfs.MemfsFileKind
import ca.oculair.baken.data.memory.memfs.MemfsLoad
import ca.oculair.baken.data.memory.memfs.MemfsPageState
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentCreateParams
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.AgentSummary
import ca.oculair.baken.data.model.AgentUpdateParams
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.model.ProjectSummary
import ca.oculair.baken.data.model.Run
import ca.oculair.baken.data.model.Tool
import ca.oculair.baken.data.model.ToolId
import ca.oculair.baken.data.projects.ProjectsPageState
import ca.oculair.baken.data.projects.key
import ca.oculair.baken.data.repository.modelcontrol.ProviderManagementState
import ca.oculair.baken.data.runs.RunMonitorState
import ca.oculair.baken.data.schedules.CronTask
import ca.oculair.baken.data.schedules.ScheduleClock
import ca.oculair.baken.data.schedules.ScheduleLibraryState
import ca.oculair.baken.data.settings.BackendConnectionTester
import ca.oculair.baken.data.settings.ChatSettings
import ca.oculair.baken.data.settings.SettingValue
import ca.oculair.baken.data.settings.SettingsContribution
import ca.oculair.baken.data.settings.SettingsGroup
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsSectionModel
import ca.oculair.baken.data.settings.SettingsStatus
import ca.oculair.baken.data.settings.SettingsTone
import ca.oculair.baken.data.skills.Skill
import ca.oculair.baken.data.templates.AgentTemplatesState
import ca.oculair.baken.data.tools.ToolLibraryState
import ca.oculair.baken.ui.canvas.LocalCanvasSessionRegistry
import ca.oculair.baken.ui.canvas.boards.ProvideCanvasBoardSource
import ca.oculair.baken.ui.memory.MemoryGraphRenderTest
import ca.oculair.baken.ui.modelcontrol.ProviderFormActions
import ca.oculair.baken.ui.modelcontrol.ProviderManagementActions
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsActions
import ca.oculair.baken.ui.settings.BackendSettingsActions
import ca.oculair.baken.ui.settings.SettingsPageServices
import ca.oculair.baken.ui.settings.SettingsPageState
import ca.oculair.baken.ui.shell.AgentEditorBinding
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageActions
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageInput
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageMapping
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageState
import ca.oculair.baken.ui.shell.pages.home.HomeGreetingOptions
import ca.oculair.baken.ui.shell.pages.home.HomePageOptions
import ca.oculair.baken.ui.shell.pages.home.InertHomeCallbacks
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspaceBinding
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspaceView
import ca.oculair.baken.ui.shell.pages.runs.RunsPageActions
import ca.oculair.baken.ui.shell.pages.runs.RunsPageState
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPageActions
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPageOptions
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPageState
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageActions
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageState
import ca.oculair.baken.ui.shell.pages.templates.TemplatesPageActions
import ca.oculair.baken.ui.shell.pages.projects.ProjectsPageActions
import ca.oculair.baken.ui.shell.shellSettingsPage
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
