package ca.oculair.baken.ui.shell.pages

import ca.oculair.baken.ui.shell.pages.conversations.FirstAgentOffer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.a2ui.A2uiAction
import ca.oculair.baken.data.home.FleetConversation
import ca.oculair.baken.data.home.FleetOverviewParams
import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.data.home.buildFleetOverview
import ca.oculair.baken.data.home.toFleetConversations
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.DisplayNames
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.util.TimelineOpenTrace
import ca.oculair.baken.data.presence.runningAgentIds
import ca.oculair.baken.data.session.agentRosterOrEmpty
import ca.oculair.baken.data.session.graph.firstAgentRoster
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellHomePrompt
import ca.oculair.baken.data.shell.ShellHomeShortcuts
import ca.oculair.baken.data.shell.ShellSkillsSection
import ca.oculair.baken.ui.host.LettaPane
import ca.oculair.baken.ui.host.LettaPaneKind
import ca.oculair.baken.ui.host.LocalHostTitlesPage
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.pages.home.HomeConnectionPanel
import ca.oculair.baken.ui.shell.pages.home.HomeConnectionState
import ca.oculair.baken.ui.shell.pages.home.HomePageCallbacks
import ca.oculair.baken.ui.shell.pages.home.HomePageNavigation
import ca.oculair.baken.ui.shell.pages.home.HomePageOptions
import ca.oculair.baken.ui.shell.pages.home.HomeGreetingOptions
import ca.oculair.baken.ui.shell.shellHomePage
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import ca.oculair.baken.ui.shell.pages.home.ProvidePlazaAnchorStorage

/** The connection hero Home waits behind until the backend is there; [wordmark] is the product's on every client. */
class ShellHomeConnection(
    val state: HomeConnectionState,
    val onRetry: () -> Unit,
    val wordmark: String = DisplayNames.WORDMARK,
)

/** The host's presentation of Home, the hero it waits behind (null once connected), and where card actions go. */
class ShellHomeHost(
    val options: HomePageOptions = HomePageOptions(),
    val connection: ShellHomeConnection? = null,
    val onA2uiAction: (A2uiAction) -> Unit = {},
)

/** What the fleet dashboard folds: the chat's conversations, the roster, and who is mid-run. */
class ShellHomeFleet(
    val conversations: List<FleetConversation>,
    val roster: List<Agent>,
    val runningAgentIds: Set<String> = emptySet(),
    /** The roster fetch was cut short; counts then read as lower bounds. */
    val rosterTruncated: Boolean = false,
)

/**
 * The fleet from backend [conversations] (hosts that list them straight from the backend: Android,
 * the browser): hidden ones dropped, and a conversation without an agent name named from [roster].
 */
internal fun shellHomeFleet(
    conversations: List<Conversation>,
    roster: List<Agent>,
    runningAgentIds: Set<String> = emptySet(),
): ShellHomeFleet {
    val names = roster.associate { it.id.value to it.name }
    val fleet = conversations.toFleetConversations().map { row ->
        if (row.agentName.isNotBlank()) row else row.copy(agentName = names[row.agentId].orEmpty())
    }
    return ShellHomeFleet(conversations = fleet, roster = roster, runningAgentIds = runningAgentIds)
}

/**
 * [ShellHomeFleetEffect] over backend [conversations] and the [roster] ([shellHomeFleet]), with who is
 * mid-run read from the mascot registry's run presence (Android, the browser).
 */
@Composable
fun ShellHomeBackendFleetEffect(controller: HomePageController, conversations: List<Conversation>, roster: List<Agent>) {
    val running = LocalMascotRegistry.current.presence.toMap().runningAgentIds()
    ShellHomeFleetEffect(controller, remember(conversations, roster, running) { shellHomeFleet(conversations, roster, running) })
}

/** Feeds [fleet] to Home's controller, refolded once a minute so its relative times stay current. */
@Composable
fun ShellHomeFleetEffect(controller: HomePageController, fleet: ShellHomeFleet) {
    val now = rememberFleetClock()
    val overview = remember(fleet.conversations, fleet.roster, fleet.runningAgentIds, fleet.rosterTruncated, now) {
        buildFleetOverview(
            FleetOverviewParams(
                recentLimit = fleet.conversations.size,
                conversations = fleet.conversations,
                rosterAgents = fleet.roster,
                runningAgentIds = fleet.runningAgentIds,
                now = now,
                rosterTruncated = fleet.rosterTruncated,
            ),
        )
    }
    LaunchedEffect(controller, overview) { controller.updateFleet(overview) }
}

@Composable
private fun rememberFleetClock(): Instant {
    var now by remember { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60.seconds)
            now = Clock.System.now()
        }
    }
    return now
}

/** The shared Home page over its controller, behind the connection hero while there is one. */
internal fun shellHomeBinding(
    graph: SessionRepositoryGraph,
    controller: HomePageController,
    host: ShellPageHost,
) = ShellPageContent<ShellDestination.Home> { destination, modifier ->
    val connection = host.home.connection
    if (connection != null) {
        HomeConnectionPanel(connection.state, connection.onRetry, modifier, wordmark = connection.wordmark)
    } else if (graph.showFirstAgentOffer()) {
        FirstAgentOffer(host.navigator.state::openNewAgent, modifier)
    } else {
        val state by controller.state.collectAsState()
        val callbacks = HomePageCallbacks(actions = controller, navigation = homeNavigation(graph, host))
        // A window header that already names the page (the compact desktop title bar) leaves Home untitled.
        val options = host.home.options.copy(runningPane = { dismiss, content ->
            LettaPane(LettaPaneKind.Adaptive(), onDismiss = dismiss) { content() }
        }).withPromptBar().withGreeting()
            .let { if (LocalHostTitlesPage.current) it.copy(showTitle = false) else it }
        ProvidePlazaAnchorStorage(host.settings) { shellHomePage(state, callbacks, options).Content(destination, modifier) }
    }
}

/** Home's prompt bar is the chat page's own composer ([HomePromptComposer]), unless the host set one. */
/** Home leads with its greeting unless the host set its own. */
private fun HomePageOptions.withGreeting(): HomePageOptions = if (greeting != null) this else copy(greeting = HomeGreetingOptions())

private fun HomePageOptions.withPromptBar(): HomePageOptions =
    if (promptBar != null) {
        this
    } else {
        copy(promptBar = { placeholder, onSubmit, modifier -> HomePromptComposer(placeholder, onSubmit, modifier) })
    }

private fun homeNavigation(graph: SessionRepositoryGraph, host: ShellPageHost): HomePageNavigation {
    val router = host.navigator
    val workspace = router.state
    // A pick from Home's Recent list is where an open begins, as the drawer's is (open-latency trace).
    val openConversation: (String) -> Unit = { router.openFleetConversation(it) }
    return HomePageNavigation(
        onSubmitPrompt = { text ->
            val rosterAgent = graph.agentRosterOrEmpty().value.firstOrNull()?.id
            router.submitHomePrompt(ShellHomePrompt(text, host.focus.agentId, rosterAgent))
        },
        onOpenConversation = { router.openFleetConversation(it.conversationId, it.agentId) },
        onOpenAgent = { router.openAgent(AgentId(it)) },
        onOpenShortcut = { shortcut -> ShellHomeShortcuts.destinationFor(shortcut)?.let(workspace::navigate) },
        onConfigureAgent = { workspace.editAgentId = AgentId(it) },
        onOpenMessage = { message -> message.conversationId?.let(openConversation) },
        onOpenTool = { workspace.navigate(ShellDestination.Skills(section = ShellSkillsSection.Tools)) },
        onOpenBlock = { workspace.navigate(ShellDestination.Memory()) },
        onA2uiAction = host.home.onA2uiAction,
    )
}

internal fun ShellWorkspaceNavigator.openFleetConversation(id: String, agent: String? = null) {
    val conversation = ConversationId(id)
    TimelineOpenTrace.requested(conversation)
    if (agent == null) openConversation(conversation) else openConversation(conversation, AgentId(agent))
}

@Composable
private fun SessionRepositoryGraph.showFirstAgentOffer(): Boolean {
    val read by remember(this) { firstAgentRoster() }.collectAsState()
    val agents by agentRepository.agents.collectAsState()
    val failure by agentRepository.refreshError.collectAsState()
    val loading by agentRepository.isRefreshing.collectAsState()
    return showFirstAgentOffer(read, agents.isEmpty(), loading, failure)
}

internal fun showFirstAgentOffer(read: Result<Unit>?, empty: Boolean, loading: Boolean, failure: Throwable?): Boolean =
    read?.isSuccess == true && empty && !loading && failure == null
