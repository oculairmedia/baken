package ca.oculair.baken.ui.shell.pages

import ca.oculair.baken.ui.chat.surface.LocalBackToChats
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.memory.MemoryParityControllerState
import ca.oculair.baken.data.memory.graph.MemoryPageState
import ca.oculair.baken.data.memory.memfs.MemfsNavigation
import ca.oculair.baken.data.memory.memfs.MemfsPageActions
import ca.oculair.baken.data.repository.modelcontrol.ModelControlSession
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.shell.CurrentFocusChatMode
import ca.oculair.baken.data.shell.CurrentFocus
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.skills.SkillsCatalogController
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.ui.shell.EmptyShellPage
import ca.oculair.baken.ui.chat.tools.ProvideToolStepExpansions
import ca.oculair.baken.ui.chat.voice.LocalOpenVoiceSettings
import ca.oculair.baken.ui.chat.voice.LocalVoiceProviderPage
import ca.oculair.baken.ui.chat.voice.LocalVoiceSetup
import ca.oculair.baken.ui.chat.voice.LocalVoiceSetupPane
import ca.oculair.baken.ui.chat.voice.VoiceSetupAccess
import ca.oculair.baken.ui.chat.voice.rememberVoiceSetupAccess
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsPage
import ca.oculair.baken.ui.chat.surface.ambient.LocalOpenProviderLogin
import ca.oculair.baken.ui.settings.VoiceProviderPage
import ca.oculair.baken.ui.settings.VoiceSetupPane
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.ShellPageDeps
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPageOptions
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPageSlots
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspaceBinding
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspacePage
import ca.oculair.baken.ui.chat.surface.timeline.rows.LocalMemoryPreview
import ca.oculair.baken.ui.shell.pages.memory.rememberMemoryWorkspaceView
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageActions
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageOptions
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageState
import ca.oculair.baken.ui.shell.shellChannelsPage
import ca.oculair.baken.ui.shell.shellSkillsPage

/** The agent the pages are about, as the host's shell focuses it. */
class ShellPageFocus(
    val agentId: AgentId?,
    val agentName: String?,
)

/**
 * The pages a platform draws with its own container or services: its chat page (null while it has
 * none to show), its Settings services, its Plugins binding (the file picker), and its compact
 * search field and refresh for the pages' headers. [fallback] draws a destination with no page.
 */
class ShellHostPages(
    val chat: ShellPageContent<ShellDestination.Chat>?,
    val settings: ShellPageContent<ShellDestination.Settings>,
    val plugins: ShellPageContent<ShellDestination.Plugins>,
    val slots: ChannelsPageSlots = ChannelsPageSlots(),
    val fallback: ShellPageContent<ShellDestination> = EmptyShellPage,
    val connected: Boolean = false,
)

/**
 * Everything the shell's pages take from a host besides the session graph
 * and the library controllers: its navigation, its focus, its own pages, Home's presentation, the
 * editor's extras, the provider session its model picker shares, and the device's settings store.
 */
class ShellPageHost(
    val navigator: ShellWorkspaceNavigator,
    val focus: ShellPageFocus,
    val pages: ShellHostPages,
    val home: ShellHomeHost,
    val agentEditor: ShellAgentEditorHost,
    val modelControl: ModelControlSession?,
    val settings: SecureSettingsStore,
)

/**
 *  (W5): the one set of shell pages every client binds - Home, Chat (and its
 * board), Memory with MemFS, Schedules, Channels, Skills/Tools, Settings, the agent editor, Providers,
 * Runs, Templates, Projects and Plugins - over [graph], [controllers] and [host]. The page on screen
 * follows the focused agent.
 */
@Composable
fun rememberShellPageDeps(
    graph: SessionRepositoryGraph,
    controllers: ShellLibraryControllers,
    host: ShellPageHost,
): ShellPageDeps {
    ShellLibraryFocusEffects(controllers, host.navigator.state.page.kind, host.navigator.state.currentFocus.agentId)
    // Voice goes through the host the session is connected to: its shared speech setup, over Iroh.
    val voiceLink = remember(graph.channelTransport) { channelVoiceLink(graph.channelTransport) }
    val voice = rememberVoiceSetupAccess(host.settings, voiceLink)
    val voiceDestination = remember(host.navigator) { VoiceProviderDestination(host.navigator) }
    return shellPageDeps(graph, controllers, host, voice, voiceDestination)
}

/**
 * [rememberShellPageDeps]'s pages, without the focus effects. [voice] is voice mode's setup, shared by
 * the chat, the Providers page and the Settings page (one store, so a save on any is seen by all);
 * null where voice mode is not offered.
 */
internal fun shellPageDeps(
    graph: SessionRepositoryGraph,
    controllers: ShellLibraryControllers,
    host: ShellPageHost,
    voice: VoiceSetupAccess? = null,
): ShellPageDeps = shellPageDeps(graph, controllers, host, voice, VoiceProviderDestination(host.navigator))

private fun shellPageDeps(
    graph: SessionRepositoryGraph,
    controllers: ShellLibraryControllers,
    host: ShellPageHost,
    voice: VoiceSetupAccess?,
    voiceDestination: VoiceProviderDestination,
): ShellPageDeps {
    val openVoice = voiceDestination::open.takeIf { host.modelControl != null && voice != null }
    // The chat remembers which tool steps the person opened, across reloads, in the device's settings,
    // and its memory steps open the shell's own Memory view.
    val chat = host.pages.chat?.let { page ->
        ShellPageContent<ShellDestination.Chat> { destination, modifier ->
            ProvideToolStepExpansions(host.settings) {
                ProvideVoiceSetup(voice, openVoice) {
                    val login = voiceDestination::openKeys.takeIf { host.modelControl != null }
                    CompositionLocalProvider(
                        LocalOpenProviderLogin provides login,
                        LocalBackToChats provides { host.navigator.state.selectFocus(CurrentFocus("chat")) },
                    ) {
                        ProvideShellMemoryPreview(controllers, host.navigator.state) { page.Content(destination, modifier) }
                    }
                }
            }
        }
    }
    val settings = host.pages.settings.let { page ->
        ShellPageContent<ShellDestination.Settings> { destination, modifier ->
            ProvideVoiceSetup(voice) { page.Content(destination, modifier) }
        }
    }
    return ShellPageDeps(
        home = shellHomeBinding(graph, controllers.home, host),
        chat = if (host.pages.connected) ShellPageContent { destination, modifier ->
            when {
                destination.agentId == null && destination.conversationId == null ->
                    ShellFleetConversations(graph, controllers.home, host.navigator, modifier)
                chat != null -> chat.Content(destination, modifier)
                else -> host.pages.fallback.Content(destination, modifier)
            }
        } else chat,
        // A board is a panel of its conversation's chat page.
        canvas = chat?.let { page -> ShellPageContent { _, modifier -> page.Content(ShellDestination.Chat(), modifier) } },
        memory = memoryPage(controllers, host),
        schedules = schedulesPage(graph, controllers, host),
        channels = channelsPage(controllers, host.pages.slots),
        skills = skillsPage(controllers, host),
        settings = settings,
        agentEditor = shellAgentEditorBinding(graph, host),
        // The speech server is listed with the providers, so the Providers page reads the same voice setup.
        providers = host.modelControl?.let { session ->
            val page = shellProvidersPage(session, graph.channelTransport, voiceDestination::takeInitialPage)
            ShellPageContent<ShellDestination.Providers> { destination, modifier ->
                ProvideVoiceSetup(voice) { page.Content(destination, modifier) }
            }
        },
        admin = shellAdminPages(graph, host),
        fallback = host.pages.fallback,
    )
}

/** [content] with voice mode's setup, and the Voice settings pane a chat press opens when it is incomplete. */
@Composable
private fun ProvideVoiceSetup(voice: VoiceSetupAccess?, openVoice: (() -> Unit)? = null, content: @Composable () -> Unit) {
    if (voice == null) return content()
    val pane = remember(voice) { voiceSetupPane(voice) }
    val providerPage = remember(voice) { voiceProviderPage(voice) }
    CompositionLocalProvider(
        LocalVoiceSetup provides voice,
        LocalVoiceSetupPane provides pane,
        LocalVoiceProviderPage provides providerPage,
        LocalOpenVoiceSettings provides openVoice,
        content = content,
    )
}

/** Android recreates its host and navigator. The provider tab travels with the workspace route. */
internal class VoiceProviderDestination(private val navigator: ShellWorkspaceNavigator) {
    fun open() = navigator.navigate(ShellDestination.Providers.Voice)

    fun openKeys() = navigator.navigate(ShellDestination.Providers.ApiKeys)

    fun takeInitialPage(): ProviderSettingsPage = when (navigator.state.page) {
        ShellDestination.Providers.Voice -> ProviderSettingsPage.VOICE
        ShellDestination.Providers.ApiKeys -> ProviderSettingsPage.API_KEYS
        else -> ProviderSettingsPage.ACCOUNTS
    }
}

private fun voiceSetupPane(voice: VoiceSetupAccess): @Composable (onDone: (Boolean) -> Unit) -> Unit =
    { onDone -> VoiceSetupPane(voice, onDone) }

/** The Voice editor in the Providers page's layout, which the Providers pane draws without knowing Settings. */
private fun voiceProviderPage(voice: VoiceSetupAccess): @Composable (Modifier) -> Unit =
    { modifier -> VoiceProviderPage(voice, modifier) }

/** [content] whose memory tool steps open the Memory view over [controllers], for the focused agent. */
@Composable
private fun ProvideShellMemoryPreview(
    controllers: ShellLibraryControllers,
    workspace: ShellWorkspaceState,
    content: @Composable () -> Unit,
) {
    val preview = remember(controllers.memory, controllers.memfs, workspace) {
        val sources = ShellMemorySources(
            memory = controllers.memory.state,
            memoryActions = controllers.memory,
            files = controllers.memfs.state,
            filesActions = guardedMemfsActions(controllers, workspace),
            selectFilesAgent = { agent ->
                if (agent == null) controllers.memfs.selectAgent(null)
                else requestMemoryAgent(controllers, workspace, agent)
            },
        )
        ShellMemoryPreview(sources) { workspace.currentFocus.agentId }
    }
    CompositionLocalProvider(LocalMemoryPreview provides preview, content = content)
}

/**
 * The shared Memory page over the memory graph and MemFS controllers, for the agent the shell's
 * destination names (the focused agent when it names none). The shell's rail, panel or phone header
 * switches the agent; the page has no picker of its own.
 */
private fun memoryPage(controllers: ShellLibraryControllers, host: ShellPageHost) =
    ShellPageContent<ShellDestination.Memory> { destination, modifier ->
        val memory by controllers.memory.state.collectAsState()
        val files by controllers.memfs.state.collectAsState()
        var view by rememberMemoryWorkspaceView()
        val workspace = host.navigator.state
        val pending = remember(workspace, controllers.memfs) { PendingMemoryFocus() }
        DisposableEffect(workspace, controllers.memfs) {
            val unregister = workspace.interceptFocus { target ->
                val files = controllers.memfs.state.value
                val targetAgent = target.agentId
                if (targetAgent != null && targetAgent.value != files.agentId && files.editor?.dirty == true) {
                    pending.target = target
                    pending.close = workspace.interceptedClosingConversation()?.let(::ConversationId)
                    controllers.memfs.selectAgent(targetAgent.value)
                    view = ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspaceView.Files
                    false
                } else {
                    true
                }
            }
            onDispose(unregister)
        }
        val agent = destination.agentId?.takeIf { it.isNotBlank() }?.let(::AgentId) ?: workspace.currentFocus.agentId
        val binding = MemoryWorkspaceBinding(
            memory = memoryForFocus(memory, agent),
            memoryActions = controllers.memory,
            files = files,
            filesActions = guardedMemfsActions(controllers, workspace, host.navigator, pending),
            onFilesAgentChange = { controllers.memfs.selectAgent(agent?.value) },
            view = view,
            onViewChange = { view = it },
        )
        CompositionLocalProvider(ca.oculair.baken.ui.memory.LocalMemoryPositions provides controllers.memoryPositions) {
            MemoryWorkspacePage(binding, modifier)
        }
    }

private fun requestMemoryAgent(controllers: ShellLibraryControllers, workspace: ShellWorkspaceState, agent: AgentId) {
    val files = controllers.memfs.state.value
    // An unsaved file holds the switch: the files controller asks first, then confirmDiscard moves the focus.
    val held = files.agentId != agent.value && files.editor?.dirty == true
    if (held || selectPageAgent(workspace, agent)) controllers.memfs.selectAgent(agent.value)
}

private class PendingMemoryFocus(
    var target: CurrentFocus? = null,
    var close: ConversationId? = null,
)

private fun guardedMemfsActions(
    controllers: ShellLibraryControllers,
    workspace: ShellWorkspaceState,
    navigator: ShellWorkspaceNavigator? = null,
    pendingFocus: PendingMemoryFocus? = null,
): MemfsPageActions =
    object : MemfsPageActions by controllers.memfs {
        override fun confirmDiscard() {
            val files = controllers.memfs.state.value
            val pendingAgent = (files.pendingNavigation as? MemfsNavigation.SwitchAgent)?.agentId
            val target = pendingFocus?.target
            if (target != null && target.agentId?.value == pendingAgent && navigator != null) {
                val close = pendingFocus.close
                pendingFocus.target = null
                pendingFocus.close = null
                controllers.memfs.confirmDiscard()
                if (close != null) {
                    if (workspace.currentFocus.conversationId == close && workspace.currentFocus.agentId?.value == files.agentId) {
                        navigator.closeConversationTab(close)
                    }
                    return
                }
                val conversation = target.conversationId
                val agent = target.agentId
                when {
                    target.pageRoute == "chat" && target.chatMode == CurrentFocusChatMode.Exact && conversation != null ->
                        if (agent != null) navigator.openConversation(conversation, agent) else navigator.openConversation(conversation)
                    target.pageRoute == "chat" && target.chatMode == CurrentFocusChatMode.New -> navigator.openNewChat(agent)
                    target.pageRoute == "chat" && agent != null -> navigator.openAgent(agent)
                    else -> workspace.selectFocus(target)
                }
                return
            }
            if (pendingAgent != null && workspace.currentFocus.agentId?.value != pendingAgent) {
                if (workspace.currentFocus.agentId?.value != files.agentId) return
                if (!selectPageAgent(workspace, AgentId(pendingAgent))) return
            }
            controllers.memfs.confirmDiscard()
        }

        override fun cancelDiscard() {
            pendingFocus?.target = null
            pendingFocus?.close = null
            controllers.memfs.cancelDiscard()
        }
    }

/** Do not render another agent's graph or expose its actions while the focused target loads. */
internal fun memoryForFocus(memory: MemoryPageState, agent: AgentId?): MemoryPageState =
    if (memory.parity.memory.selectedAgentId == agent?.value) {
        memory
    } else {
        MemoryPageState(parity = MemoryParityControllerState(
            isLoading = memory.parity.isLoading,
            errorMessage = memory.parity.errorMessage,
        ))
    }

/** Publish the chosen agent together with a cleared conversation, before starting its queries. */
private fun selectPageAgent(workspace: ShellWorkspaceState, agent: AgentId): Boolean {
    if (workspace.currentFocus.agentId == agent) return true
    return workspace.selectFocus(workspace.currentFocus.copy(
        agentId = agent, conversationId = null, chatMode = CurrentFocusChatMode.Resume,
    ))
}

private fun channelsPage(controllers: ShellLibraryControllers, slots: ChannelsPageSlots) =
    ShellPageContent<ShellDestination.Channels> { destination, modifier ->
        val state by controllers.channels.state.collectAsState()
        shellChannelsPage(state, controllers.channels, ChannelsPageOptions(slots = slots)).Content(destination, modifier)
    }

/** The shared Skills page (skills, then the agent's tools). */
private fun skillsPage(controllers: ShellLibraryControllers, host: ShellPageHost) =
    ShellPageContent<ShellDestination.Skills> { destination, modifier ->
        val catalog by controllers.skills.state.collectAsState()
        val tools by controllers.tools.state.collectAsState()
        val skills = controllers.skills
        val toolLibrary = controllers.tools
        val focused = host.navigator.state.currentFocus.agentId
        val matchesFocus = focused != null && catalog.agentId == focused.value && !catalog.isLoading
        val state = SkillsPageState(
            skills = catalog.skills,
            installedSkillNames = catalog.installedSkillNames.takeIf { matchesFocus }.orEmpty(),
            skillsLoading = catalog.isLoading,
            skillsError = catalog.errorMessage,
            skillActionError = catalog.actionError,
            canManageSkills = catalog.canManage && matchesFocus,
            focusedAgentName = host.focus.agentName.takeIf { host.focus.agentId == focused },
            tools = tools,
        )
        val actions = SkillsPageActions(
            onRefreshSkills = { skills.reload(host.navigator.state.currentFocus.agentId?.value) },
            onInstallSkill = { name -> if (skillsMatchFocus(skills, host.navigator.state)) skills.install(name) },
            onUninstallSkill = { name -> if (skillsMatchFocus(skills, host.navigator.state)) skills.uninstall(name) },
            onDismissSkillActionError = skills::dismissActionError,
            onRefreshTools = toolLibrary::loadTools,
            onToolTagToggled = toolLibrary::toggleTag,
            onClearToolTags = toolLibrary::clearTags,
            onLoadMoreTools = toolLibrary::loadMoreTools,
        )
        shellSkillsPage(state, actions, SkillsPageOptions(slots = host.pages.slots)).Content(destination, modifier)
    }

private fun skillsMatchFocus(skills: SkillsCatalogController, workspace: ShellWorkspaceState): Boolean {
    val agent = workspace.currentFocus.agentId ?: return false
    val catalog = skills.state.value
    return catalog.agentId == agent.value && !catalog.isLoading
}

/**
 * The way into the Providers page, or null while there is none: the page is bound only with a
 * model-control session, so without one nothing (Settings, search) may point at it, and Settings lists
 * the Voice setup itself instead.
 */
fun providersEntry(modelControl: ModelControlSession?, open: () -> Unit): (() -> Unit)? =
    open.takeIf { modelControl != null }
