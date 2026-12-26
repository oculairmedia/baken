package ca.oculair.baken.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.agenteditor.AgentEditorController
import ca.oculair.baken.data.channel.ChannelsPageActions
import ca.oculair.baken.data.channel.ChannelsPageState
import ca.oculair.baken.data.home.HomePageState
import ca.oculair.baken.data.projects.ProjectsPageState
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellPageKind
import ca.oculair.baken.data.shell.ShellSkillsSection
import ca.oculair.baken.data.shell.ShellSettingsSection
import ca.oculair.baken.data.templates.AgentTemplatesState
import ca.oculair.baken.ui.agenteditor.AgentEditorPage
import ca.oculair.baken.ui.agenteditor.AgentEditorPageOptions
import ca.oculair.baken.ui.settings.SettingsPage
import ca.oculair.baken.ui.settings.SettingsPageServices
import ca.oculair.baken.ui.settings.SettingsPageState
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPage
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPageOptions
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPageSlots
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPage
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageActions
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageState
import ca.oculair.baken.ui.shell.pages.home.HomePage
import ca.oculair.baken.ui.shell.pages.home.HomePageCallbacks
import ca.oculair.baken.ui.shell.pages.home.HomePageOptions
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspaceBinding
import ca.oculair.baken.ui.shell.pages.memory.MemoryWorkspacePage
import ca.oculair.baken.ui.shell.pages.projects.ProjectsPage
import ca.oculair.baken.ui.shell.pages.projects.ProjectsPageActions
import ca.oculair.baken.ui.shell.pages.projects.ProjectsUnavailable
import ca.oculair.baken.ui.shell.pages.runs.RunsPage
import ca.oculair.baken.ui.shell.pages.runs.RunsPageActions
import ca.oculair.baken.ui.shell.pages.runs.RunsPageState
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPage
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPageActions
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPageOptions
import ca.oculair.baken.ui.shell.pages.schedules.SchedulesPageState
import ca.oculair.baken.ui.shell.pages.skills.SkillsPage
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageActions
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageOptions
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageSection
import ca.oculair.baken.ui.shell.pages.skills.SkillsPageState
import ca.oculair.baken.ui.shell.pages.templates.TemplatesPage
import ca.oculair.baken.ui.shell.pages.templates.TemplatesPageActions

/** Draws the page for one kind of destination. */
fun interface ShellPageContent<in D : ShellDestination> {
    @Composable
    fun Content(destination: D, modifier: Modifier)
}

/**
 *  (hard cut S5, primitive P8): what [ShellPage] draws each destination with.
 *
 * A host fills only the pages it can show right now (Android builds one per nav entry, the desktop
 * and web all of theirs); a destination without one goes to [fallback].
 *
 * - The shared pages ([home], [channels], [skills], [schedules], [memory], [settings], and the [admin] pages) are built from the shared
 *   page bindings below ([shellHomePage],...), so the page itself is always the sharedUI one.
 * - [chat] is the platform's chat-page container: it binds the shared ChatSurface to the platform's
 *   session port (DesktopSharedChatPage, SharedChatPage, WebSharedChatPage). It stays a slot.
 * - [fallback] is TEMPORARY: the platform pages that have no shared page yet (listed in the bead
 *    and in the hosts' fallbacks). Each later slice moves one into sharedUI
 *   and deletes its fallback branch; copying a fallback page into another platform is a review blocker.
 */
class ShellPageDeps(
    home: ShellPageContent<ShellDestination.Home>? = null,
    chat: ShellPageContent<ShellDestination.Chat>? = null,
    canvas: ShellPageContent<ShellDestination.Canvas>? = null,
    memory: ShellPageContent<ShellDestination.Memory>? = null,
    schedules: ShellPageContent<ShellDestination.Schedules>? = null,
    channels: ShellPageContent<ShellDestination.Channels>? = null,
    skills: ShellPageContent<ShellDestination.Skills>? = null,
    settings: ShellPageContent<ShellDestination.Settings>? = null,
    agentEditor: ShellPageContent<ShellDestination.AgentEditor>? = null,
    providers: ShellPageContent<ShellDestination.Providers>? = null,
    admin: ShellAdminPages = ShellAdminPages(),
    val fallback: ShellPageContent<ShellDestination> = EmptyShellPage,
) {
    // Each page is registered under the kind of the destination type it was typed for above, so
    // the lookup in [pageFor] always hands a page the destination type it expects.
    private val pages: Map<ShellPageKind, ShellPageContent<*>> = listOf(
        ShellPageKind.Home to home,
        ShellPageKind.Chat to chat,
        ShellPageKind.Canvas to canvas,
        ShellPageKind.Memory to memory,
        ShellPageKind.Schedules to schedules,
        ShellPageKind.Channels to channels,
        ShellPageKind.Skills to skills,
        ShellPageKind.Settings to settings,
        ShellPageKind.AgentEditor to agentEditor,
        ShellPageKind.Providers to providers,
        ShellPageKind.Runs to admin.runs,
        ShellPageKind.Templates to admin.templates,
        ShellPageKind.Projects to admin.projects,
        ShellPageKind.Plugins to admin.plugins,
    ).mapNotNull { (kind, page) -> page?.let { kind to it } }.toMap()

    /**
     *  (S10): Overview has no page of its own. It is the Settings page opened
     * on its diagnostics section, so a host with a Settings page never needs a fallback for it.
     */
    private val overview: ShellPageContent<ShellDestination>? = settings?.let { page ->
        ShellPageContent { _, modifier -> page.Content(ShellDestination.Settings(ShellSettingsSection.About), modifier) }
    }

    /** The kinds this host draws with a page of its own (not the fallback). */
    val registered: Set<ShellPageKind> get() = if (overview != null) pages.keys + ShellPageKind.Overview else pages.keys

    @Suppress("UNCHECKED_CAST")
    internal fun pageFor(destination: ShellDestination): ShellPageContent<ShellDestination> =
        pages[destination.kind] as ShellPageContent<ShellDestination>?
            ?: overview?.takeIf { destination.kind == ShellPageKind.Overview }
            ?: fallback
}

/**
 * The fleet's admin pages (the run monitor, the starter templates, the projects
 * catalog), built from [shellRunsPage], [shellTemplatesPage] and [shellProjectsPage].
 */
class ShellAdminPages(
    val runs: ShellPageContent<ShellDestination.Runs>? = null,
    val templates: ShellPageContent<ShellDestination.Templates>? = null,
    val projects: ShellPageContent<ShellDestination.Projects>? = null,
    /** The host's plugins, built from [ca.oculair.baken.ui.shell.pages.plugins.shellPluginsPage]. */
    val plugins: ShellPageContent<ShellDestination.Plugins>? = null,
)

internal object ShellPageTags {
    const val EMPTY = "shell_page_empty"
}

/** A destination nobody can draw here: an empty page rather than a crash. */
internal val EmptyShellPage = ShellPageContent<ShellDestination> { _, modifier ->
    Box(modifier.fillMaxSize().testTag(ShellPageTags.EMPTY))
}

/**
 * The only page switch of the shell: [destination] -> its page. Platform navigation hosts map their
 * routes, deep links and back stack to a [ShellDestination] and call this; they never pick a page.
 * Every page but the chat rests below the workspace's floating chrome
 * ([LocalShellFloatingChromeInset]); the chat draws under it and rests its own content below it.
 */
@Composable
fun ShellPage(destination: ShellDestination, deps: ShellPageDeps, modifier: Modifier = Modifier) {
    val pageModifier = if (destination.kind == ShellPageKind.Chat) modifier else modifier.belowFloatingChrome()
    // One state scope per kind of page: leaving Memory for Channels never hands Memory's saved view to Channels.
    key(destination.kind) { deps.pageFor(destination).Content(destination, pageModifier) }
}

// --- the shared pages ---------------------------------------------------------------------------

/** The shared Home page. */
fun shellHomePage(
    state: HomePageState,
    callbacks: HomePageCallbacks,
    options: HomePageOptions = HomePageOptions(),
) = ShellPageContent<ShellDestination.Home> { _, modifier ->
    HomePage(state = state, callbacks = callbacks, modifier = modifier, options = options)
}

/** The shared Channels page. */
internal fun shellChannelsPage(
    state: ChannelsPageState,
    actions: ChannelsPageActions,
    options: ChannelsPageOptions = ChannelsPageOptions(),
) = ShellPageContent<ShellDestination.Channels> { _, modifier ->
    ChannelsPage(state = state, actions = actions, modifier = modifier, options = options)
}

/** The shared Skills page, opened on the destination's section (the Tools anchor). */
internal fun shellSkillsPage(
    state: SkillsPageState,
    actions: SkillsPageActions,
    options: SkillsPageOptions = SkillsPageOptions(),
) = ShellPageContent<ShellDestination.Skills> { destination, modifier ->
    SkillsPage(
        state = state,
        actions = actions,
        modifier = modifier,
        options = options.copy(initialSection = destination.section.toPageSection()),
    )
}

/** The shared Schedules page. */
internal fun shellSchedulesPage(
    state: SchedulesPageState,
    actions: SchedulesPageActions,
    options: SchedulesPageOptions = SchedulesPageOptions(),
) = ShellPageContent<ShellDestination.Schedules> { _, modifier ->
    SchedulesPage(state = state, actions = actions, modifier = modifier, options = options)
}

/** The shared Memory page: the block graph and the agent's files. */
internal fun shellMemoryPage(binding: MemoryWorkspaceBinding) = ShellPageContent<ShellDestination.Memory> { _, modifier ->
    MemoryWorkspacePage(binding = binding, modifier = modifier)
}

/**
 * A chat destination without an agent: the fleet conversations page. A host
 * whose chat page is its own container registers this only where a chat route has no agent. It is
 * a list, not the chat surface, so it rests below the floating chrome itself.
 */
internal fun shellConversationsPage(
    state: ConversationsPageState,
    actions: ConversationsPageActions,
) = ShellPageContent<ShellDestination.Chat> { _, modifier ->
    ConversationsPage(state = state, actions = actions, modifier = modifier.belowFloatingChrome())
}

/** The shared Settings page, opened on the destination's section (Pairing, About). */
fun shellSettingsPage(
    state: SettingsPageState,
    services: SettingsPageServices,
    onBack: (() -> Unit)? = null,
) = ShellPageContent<ShellDestination.Settings> { destination, modifier ->
    SettingsPage(state = state.copy(section = destination.section ?: state.section),
        services = services, modifier = modifier, onBack = onBack)
}

/**
 *  (hard cut S15): what the shared agent editor is bound to. [controller] is the
 * host's editor for an agent id (null: a new agent), kept by the host for as long as it shows the page
 * (Android's view model, the desktop pane's composition); [options] wires the page for that editor.
 */
internal class AgentEditorBinding(
    val controller: @Composable (agentId: String?) -> AgentEditorController,
    val options: @Composable (agentId: String?, controller: AgentEditorController) -> AgentEditorPageOptions =
        { _, _ -> AgentEditorPageOptions() },
)

/**
 * Whether the host frames the page it draws (the desktop's side pane draws the editor's title and
 * close), so the page draws no Back of its own. Where the page is the window's page, it is not framed.
 */
val LocalShellPageFramed = staticCompositionLocalOf { false }

/** The shared agent editor, for the destination's agent or a new one. */
internal fun shellAgentEditorPage(binding: AgentEditorBinding) = ShellPageContent<ShellDestination.AgentEditor> { destination, modifier ->
    val controller = binding.controller(destination.agentId)
    val state by controller.state.collectAsState()
    AgentEditorPage(state = state, actions = controller, options = binding.options(destination.agentId, controller), modifier = modifier)
}

/** The shared run monitor; [slots] are the host's search field and refresh. */
internal fun shellRunsPage(
    state: RunsPageState,
    actions: RunsPageActions,
    slots: ChannelsPageSlots = ChannelsPageSlots(),
) = ShellPageContent<ShellDestination.Runs> { _, modifier ->
    RunsPage(state = state, actions = actions, modifier = modifier, slots = slots)
}

/** The shared starter templates. */
internal fun shellTemplatesPage(state: AgentTemplatesState, actions: TemplatesPageActions) =
    ShellPageContent<ShellDestination.Templates> { _, modifier ->
        TemplatesPage(state = state, actions = actions, modifier = modifier)
    }

/**
 * The shared projects catalog. Projects ride an Iroh host's relay: a host
 * whose backend cannot list them binds [shellProjectsUnavailablePage] instead.
 */
internal fun shellProjectsPage(
    state: ProjectsPageState,
    actions: ProjectsPageActions,
    slots: ChannelsPageSlots = ChannelsPageSlots(),
) = ShellPageContent<ShellDestination.Projects> { _, modifier ->
    ProjectsPage(state = state, actions = actions, modifier = modifier, slots = slots)
}

/** The Projects destination on a backend without projects: says so, and why. */
internal fun shellProjectsUnavailablePage(onOpenSettings: (() -> Unit)? = null) =
    ShellPageContent<ShellDestination.Projects> { _, modifier ->
        ProjectsUnavailable(onOpenSettings = onOpenSettings, modifier = modifier)
    }

internal fun ShellSkillsSection.toPageSection(): SkillsPageSection = when (this) {
    ShellSkillsSection.Skills -> SkillsPageSection.Skills
    ShellSkillsSection.Tools -> SkillsPageSection.Tools
}

internal fun SkillsPageSection.toShellSection(): ShellSkillsSection = when (this) {
    SkillsPageSection.Skills -> ShellSkillsSection.Skills
    SkillsPageSection.Tools -> ShellSkillsSection.Tools
}
