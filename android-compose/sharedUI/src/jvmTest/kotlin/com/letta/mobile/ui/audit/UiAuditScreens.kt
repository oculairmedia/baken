package com.letta.mobile.ui.audit

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import com.letta.mobile.data.lens.LensDestination
import com.letta.mobile.data.plugin.catalog.inMemoryLiveViewsSetting
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellPageKind
import com.letta.mobile.data.shell.ShellSettingsSection
import com.letta.mobile.data.shell.ShellSkillsSection
import com.letta.mobile.ui.canvas.CanvasLayout
import com.letta.mobile.ui.canvas.CanvasWorkspace
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.session.ChatSurfacePresentation
import com.letta.mobile.ui.chat.surface.ChatSurface
import com.letta.mobile.ui.chat.surface.ChatSurfacePlatform
import com.letta.mobile.ui.devfixtures.FakePluginCatalog
import com.letta.mobile.ui.devfixtures.FixtureChatSessionPort
import com.letta.mobile.ui.devfixtures.MicStandIn
import com.letta.mobile.ui.devfixtures.PhoneFixtures
import com.letta.mobile.ui.devfixtures.StandInMascotHost
import com.letta.mobile.ui.mascot.FakeMascotShell
import com.letta.mobile.ui.mascot.LocalMascotHost
import com.letta.mobile.ui.mascot.MascotTransportLayer
import com.letta.mobile.ui.memory.MemoryGraphRenderTest
import com.letta.mobile.ui.modelcontrol.ModelControlUiFixtures
import com.letta.mobile.ui.modelcontrol.ProviderSettingsPane
import com.letta.mobile.ui.shell.ShellPageContent
import com.letta.mobile.ui.shell.belowFloatingChrome
import com.letta.mobile.ui.shell.pages.memory.MemoryWorkspaceView
import com.letta.mobile.ui.shell.pages.plugins.PluginsPageBinding
import com.letta.mobile.ui.shell.pages.plugins.shellPluginsPage
import com.letta.mobile.ui.shell.shellAgentEditorPage
import com.letta.mobile.ui.shell.shellChannelsPage
import com.letta.mobile.ui.shell.shellConversationsPage
import com.letta.mobile.ui.shell.shellHomePage
import com.letta.mobile.ui.shell.shellMemoryPage
import com.letta.mobile.ui.shell.shellProjectsPage
import com.letta.mobile.ui.shell.shellRunsPage
import com.letta.mobile.ui.shell.shellSchedulesPage
import com.letta.mobile.ui.shell.shellSkillsPage
import com.letta.mobile.ui.shell.shellTemplatesPage
import com.letta.mobile.ui.audit.UiAuditFixtures as F

/** The states a screen is captured in. */
internal object UiAuditStates {
    const val LOADED = "loaded"
    const val EMPTY = "empty"
    const val PANEL_CLOSED = "panel-closed"
    const val DRAWER_OPEN = "drawer-open"
}

/**
 * One captured screen: a [route] (the page kind's route name) in one [state], drawn by [content]
 * inside the shared workspace. [purpose] tells the reviewer what the screen is for. [settleMillis]
 * is how long the clock runs before the capture (the memory graph blooms for seconds).
 */
internal class UiAuditScreen(
    val kind: ShellPageKind,
    val state: String,
    val purpose: String,
    val settleMillis: Long = 0,
    val route: String = kind.routeName(),
    val content: @Composable () -> Unit,
)

private fun ShellPageKind.routeName(): String = name.replace(Regex("([a-z])([A-Z])"), "$1-$2").lowercase()

/**
 * A shell page in the workspace: [chrome] around [page] drawn for [destination], resting below the
 * floating chrome as [com.letta.mobile.ui.shell.ShellPage] places every page but the chat.
 */
private fun <D : ShellDestination> paged(chrome: UiAuditChrome, destination: D, page: ShellPageContent<D>): @Composable () -> Unit = {
    UiAuditShell(chrome.copy(page = destination)) { modifier ->
        page.Content(destination, if (destination.kind == ShellPageKind.Chat) modifier else modifier.belowFloatingChrome())
    }
}

/** Any page body in the workspace; [belowChrome] false for the chat, which rests its own content below the chrome. */
private fun framed(
    chrome: UiAuditChrome,
    belowChrome: Boolean = true,
    page: @Composable (Modifier) -> Unit,
): @Composable () -> Unit = {
    UiAuditShell(chrome) { modifier -> page(if (belowChrome) modifier.belowFloatingChrome() else modifier) }
}

private const val SECTION_SCROLL_MILLIS = 2_000L

private val chats = UiAuditChrome("Release train check-in", section = LensDestination.Conversations)

/** Every screen the UI audit captures, route by route. */
internal object UiAuditScreens {
    /** Page kinds with no screen of their own here, and why. */
    val notCapturedHere: Map<ShellPageKind, String> = mapOf(
        ShellPageKind.Overview to "drawn as the Settings page on its About section (settings/about)",
    )

    val all: List<UiAuditScreen> by lazy { home() + chat() + canvas() + memory() + library() + settings() + admin() }

    private fun home(): List<UiAuditScreen> {
        val loaded = shellHomePage(F.homeLoaded, F.homeCallbacks, F.homeOptions)
        val home = UiAuditChrome("Home", home = true)
        return listOf(
            UiAuditScreen(
                ShellPageKind.Home, UiAuditStates.LOADED,
                "The fleet dashboard: greeting, prompt bar, pinned items, recent conversations and agents.",
                content = paged(home, ShellDestination.Home, loaded),
            ),
            UiAuditScreen(
                ShellPageKind.Home, UiAuditStates.EMPTY, "Home for a person with no agents yet.",
                content = paged(
                    home.copy(emptyNavigation = true),
                    ShellDestination.Home,
                    shellHomePage(F.homeEmpty, F.homeCallbacks, F.homeOptions),
                ),
            ),
            UiAuditScreen(
                ShellPageKind.Home, UiAuditStates.PANEL_CLOSED, "Home with the agent panel collapsed.",
                content = paged(home.copy(panelOpen = false), ShellDestination.Home, loaded),
            ),
            UiAuditScreen(
                ShellPageKind.Home, UiAuditStates.DRAWER_OPEN, "Home with the compact window's navigation drawer open.",
                content = paged(home.copy(drawerOpen = true), ShellDestination.Home, loaded),
            ),
        )
    }

    private fun chat(): List<UiAuditScreen> = listOf(
        UiAuditScreen(
            ShellPageKind.Chat, UiAuditStates.LOADED,
            "A conversation: timeline with reasoning, a tool call and a reply, and the composer.",
            content = framed(chats, belowChrome = false) { modifier ->
                ChatPage(ChatSurfacePresentation.ChatFirst, withCanvas = false, modifier)
            },
        ),
        UiAuditScreen(
            ShellPageKind.Chat, "canvas-mode", "The conversation in canvas mode: the board first, the chat head docked.",
            content = framed(chats, belowChrome = false) { modifier ->
                ChatPage(ChatSurfacePresentation.CanvasFirst, withCanvas = true, modifier)
            },
        ),
        UiAuditScreen(
            ShellPageKind.Chat, "conversations", "Every conversation across agents, pinned first then by day.", route = "chat-list",
            content = paged(
                UiAuditChrome("Conversations", section = LensDestination.Conversations, conversationsPage = true),
                ShellDestination.Chat(),
                shellConversationsPage(F.conversationsLoaded, F.conversationsActions),
            ),
        ),
        UiAuditScreen(
            ShellPageKind.Chat, UiAuditStates.EMPTY, "The conversation list before any agent exists.", route = "chat-list",
            content = paged(
                UiAuditChrome("Conversations", emptyNavigation = true, conversationsPage = true),
                ShellDestination.Chat(),
                shellConversationsPage(F.conversationsNoAgents, F.conversationsActions),
            ),
        ),
    )

    private fun canvas(): List<UiAuditScreen> = listOf(
        UiAuditScreen(ShellPageKind.Canvas, UiAuditStates.LOADED, "A library board open as the page.") {
            UiAuditBoard { board ->
                UiAuditShell(UiAuditChrome("Roadmap board")) { modifier ->
                    CanvasWorkspace(modifier = modifier.belowFloatingChrome().fillMaxSize(), session = board.session, showTitle = true)
                }
            }
        },
        UiAuditScreen(ShellPageKind.Canvas, "beside-chat", "The conversation with a board mounted beside it in the canvas lane.") {
            UiAuditBoard { board ->
                UiAuditShell(chats.copy(board = board.id)) { modifier ->
                    ChatPage(ChatSurfacePresentation.ChatFirst, withCanvas = false, modifier)
                }
            }
        },
        UiAuditScreen(
            ShellPageKind.Canvas, UiAuditStates.EMPTY, "A canvas with no board open.",
            content = framed(UiAuditChrome("Canvas")) { modifier ->
                CanvasWorkspace(modifier = modifier.fillMaxSize(), layout = CanvasLayout.AUTO)
            },
        ),
    )

    private fun memory(): List<UiAuditScreen> {
        val chrome = UiAuditChrome("Memory", section = LensDestination.Memory)
        val destination = ShellDestination.Memory("agent-a")
        return listOf(
            UiAuditScreen(
                ShellPageKind.Memory, UiAuditStates.LOADED, "The agent's memory graph with a block open.",
                settleMillis = MemoryGraphRenderTest.BLOOM_SETTLE_MILLIS,
                content = paged(chrome, destination, shellMemoryPage(F.memory(MemoryWorkspaceView.Blocks, loaded = true))),
            ),
            UiAuditScreen(
                ShellPageKind.Memory, "files", "The agent's memory files (MemFS).",
                content = paged(chrome, destination, shellMemoryPage(F.memory(MemoryWorkspaceView.Files, loaded = true))),
            ),
            UiAuditScreen(
                ShellPageKind.Memory, UiAuditStates.EMPTY, "Memory before any block loads.",
                content = paged(chrome, destination, shellMemoryPage(F.memory(MemoryWorkspaceView.Blocks, loaded = false))),
            ),
        )
    }

    private fun library(): List<UiAuditScreen> {
        val schedules = UiAuditChrome("Schedules", section = LensDestination.Schedules)
        val channels = UiAuditChrome("Channels", section = LensDestination.Channels)
        val skills = UiAuditChrome("Skills", section = LensDestination.Skills)
        return listOf(
            UiAuditScreen(
                ShellPageKind.Schedules, UiAuditStates.LOADED, "The agent's schedules: recurring crons on the agenda.",
                content = paged(
                    schedules,
                    ShellDestination.Schedules("agent-a"),
                    shellSchedulesPage(F.schedulesLoaded, F.schedulesActions, F.schedulesOptions),
                ),
            ),
            UiAuditScreen(
                ShellPageKind.Schedules, UiAuditStates.EMPTY, "Schedules with nothing scheduled.",
                content = paged(
                    schedules,
                    ShellDestination.Schedules("agent-a"),
                    shellSchedulesPage(F.schedulesEmpty, F.schedulesActions, F.schedulesOptions),
                ),
            ),
            UiAuditScreen(
                ShellPageKind.Channels, UiAuditStates.LOADED, "The backend channels and their connection status.",
                content = paged(channels, ShellDestination.Channels, shellChannelsPage(F.channelsLoaded, F.channelsActions)),
            ),
            UiAuditScreen(
                ShellPageKind.Channels, UiAuditStates.EMPTY, "Channels with none connected.",
                content = paged(channels, ShellDestination.Channels, shellChannelsPage(F.channelsEmpty, F.channelsActions)),
            ),
            UiAuditScreen(
                ShellPageKind.Skills, UiAuditStates.LOADED, "Installable skills and which are on for the agent.",
                content = paged(skills, ShellDestination.Skills("agent-a"), shellSkillsPage(F.skillsLoaded, F.skillsActions)),
            ),
            UiAuditScreen(
                ShellPageKind.Skills, "tools", "The tool library section of the Skills page.",
                content = paged(
                    skills, ShellDestination.Skills("agent-a", ShellSkillsSection.Tools), shellSkillsPage(F.skillsLoaded, F.skillsActions),
                ),
            ),
            UiAuditScreen(
                ShellPageKind.Skills, UiAuditStates.EMPTY, "Skills with nothing to install.",
                content = paged(skills, ShellDestination.Skills("agent-a"), shellSkillsPage(F.skillsEmpty, F.skillsActions)),
            ),
            UiAuditScreen(
                ShellPageKind.AgentEditor, UiAuditStates.LOADED, "Editing an existing agent: identity, model, tools, system prompt.",
                content = paged(UiAuditChrome("Ada"), ShellDestination.AgentEditor("a-1"), shellAgentEditorPage(F.agentEditor)),
            ),
            UiAuditScreen(
                ShellPageKind.AgentEditor, UiAuditStates.EMPTY, "Creating a new agent from a starter.",
                content = paged(UiAuditChrome("New agent"), ShellDestination.AgentEditor(null), shellAgentEditorPage(F.agentEditor)),
            ),
        )
    }

    private fun settings(): List<UiAuditScreen> {
        val chrome = UiAuditChrome("Settings")
        val opening = listOf(
            UiAuditScreen(
                ShellPageKind.Settings, UiAuditStates.LOADED, "Settings as it opens: every group of a connected, signed-in backend.",
                content = paged(chrome, ShellDestination.Settings(), F.settingsLoaded),
            ),
            UiAuditScreen(
                ShellPageKind.Settings, UiAuditStates.EMPTY, "Settings before a backend is configured.",
                content = paged(chrome.copy(emptyNavigation = true), ShellDestination.Settings(), F.settingsUnconfigured),
            ),
        )
        return opening + ShellSettingsSection.entries.map { section ->
            UiAuditScreen(
                ShellPageKind.Settings, section.name.lowercase(), "Settings opened on its ${section.name} section.",
                // The section scrolls into view after the page's first frame: give it time to land.
                settleMillis = SECTION_SCROLL_MILLIS,
                content = paged(chrome, ShellDestination.Settings(section), F.settingsLoaded),
            )
        }
    }

    private fun admin(): List<UiAuditScreen> = providersAndRuns() + catalogs()

    private fun providersAndRuns(): List<UiAuditScreen> = listOf(
        UiAuditScreen(
            ShellPageKind.Providers, UiAuditStates.LOADED, "Provider accounts, API keys and the models the picker shows.",
            content = framed(UiAuditChrome("Providers", page = ShellDestination.Providers)) { modifier ->
                ProviderSettingsPane(ModelControlUiFixtures.managementState(), F.providerActions, modifier)
            },
        ),
        UiAuditScreen(
            ShellPageKind.Providers, UiAuditStates.EMPTY, "Providers with no account connected.",
            content = framed(UiAuditChrome("Providers", page = ShellDestination.Providers)) { modifier -> ProviderSettingsPane(
                F.providersEmpty,
                F.providerActions,
                modifier,
            ) },
        ),
        UiAuditScreen(
            ShellPageKind.Runs, UiAuditStates.LOADED, "Every agent's runs, active ones first.",
            content = paged(UiAuditChrome("Runs"), ShellDestination.Runs, shellRunsPage(F.runsLoaded, F.runsActions)),
        ),
        UiAuditScreen(
            ShellPageKind.Runs, UiAuditStates.EMPTY, "The run monitor with no runs.",
            content = paged(UiAuditChrome("Runs"), ShellDestination.Runs, shellRunsPage(F.runsEmpty, F.runsActions)),
        ),
    )

    private fun catalogs(): List<UiAuditScreen> = listOf(
        UiAuditScreen(
            ShellPageKind.Templates, UiAuditStates.LOADED, "The starter templates a new agent is made from.",
            content = paged(
                UiAuditChrome("Templates"),
                ShellDestination.Templates,
                shellTemplatesPage(F.templatesLoaded, F.templatesActions),
            ),
        ),
        UiAuditScreen(
            ShellPageKind.Templates, UiAuditStates.EMPTY, "No templates available.",
            content = paged(
                UiAuditChrome("Templates"),
                ShellDestination.Templates,
                shellTemplatesPage(F.templatesEmpty, F.templatesActions),
            ),
        ),
        UiAuditScreen(
            ShellPageKind.Projects, UiAuditStates.LOADED, "The projects catalog with one pinned project.",
            content = paged(UiAuditChrome("Projects"), ShellDestination.Projects, shellProjectsPage(F.projectsLoaded, F.projectsActions)),
        ),
        UiAuditScreen(
            ShellPageKind.Projects, UiAuditStates.EMPTY, "No projects yet.",
            content = paged(UiAuditChrome("Projects"), ShellDestination.Projects, shellProjectsPage(F.projectsEmpty, F.projectsActions)),
        ),
        UiAuditScreen(
            ShellPageKind.Plugins, UiAuditStates.LOADED, "The host's plugins: one enabled, one faulted.",
            content = paged(
                UiAuditChrome("Plugins"),
                ShellDestination.Plugins,
                shellPluginsPage(
                    PluginsPageBinding(
                        FakePluginCatalog(FakePluginCatalog.SamplePlugins),
                        pickPackage = { null },
                        liveViews = inMemoryLiveViewsSetting(false),
                    ),
                ),
            ),
        ),
        UiAuditScreen(
            ShellPageKind.Plugins, UiAuditStates.EMPTY, "No plugins installed.",
            content = paged(UiAuditChrome("Plugins"), ShellDestination.Plugins, shellPluginsPage(PluginsPageBinding(FakePluginCatalog()))),
        ),
    )
}

/** The shared chat page over the phone fixtures' conversation, with the stand-in mascot. */
@Composable
private fun ChatPage(presentation: ChatSurfacePresentation, withCanvas: Boolean, modifier: Modifier) {
    FakeMascotShell(PhoneFixtures.AGENT_ID).Provide {
        CompositionLocalProvider(LocalMascotHost provides StandInMascotHost) {
            MascotTransportLayer {
                ChatSurface(
                    port = FixtureChatSessionPort(PhoneFixtures.state, PhoneFixtures.idleComposer),
                    presentation = presentation,
                    onIntent = {},
                    host = ChatSurfaceHost(openCanvas = {}, openAgentPane = {}, openAgentSwitcher = {}, showOnCanvas = {}),
                    platform = ChatSurfacePlatform(showKeyboardHints = true, voiceInput = { _ -> MicStandIn() }),
                    canvas = if (withCanvas) { { _ -> CanvasWorkspace(showTitle = false) } } else null,
                    modifier = modifier,
                )
            }
        }
    }
}
