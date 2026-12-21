@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.placement

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import ca.oculair.baken.core.ffi.CatalogHolding
import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.ReplicationStatus
import ca.oculair.baken.data.desktopshell.ShellLayoutReducer
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.membership.agentReplicationSource
import ca.oculair.baken.data.settings.SettingsSectionModel
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelTags
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceSlots
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.LocalShellMembers
import ca.oculair.baken.ui.shell.workspace.ShellWindowChrome
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceDrawer
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceEvents
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceLayout
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigation
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigationActions
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private const val OpenAgent = "agent-a"
private const val PageTag = "replication-page"
private val WindowHeight = 900.dp
private val Widths = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
private val Slack = 1.dp

/**
 * replication-v1 R-10 through the real path: a core node's replication, membership and presence streams, driven by the
 * shared fixture `replication/replication-v1.json`, fold through the host's source into the workspace, which draws one
 * quiet chip in the agent panel. Caught up, behind by N and holder offline each read as the fixture says;
 * at every checked width the chip stays inside the window and on one line; a wide window's tap shows the members view
 * beside the page, a phone offers no tap; a host with no source shows nothing.
 */
class ShellReplicationIndicatorTest {
    private val fixture: JsonObject = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "docs/reference/contracts/replication/replication-v1.json") }
        .first { it.isFile }
        .readText()
        .let { Json.parseToJsonElement(it).jsonObject }
    private val ids = fixture.getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content }
    private val self = ids.getValue("B")
    private val holder = ids.getValue("A")

    /** The fold case named [name], as a core node with that status and the holder's presence. */
    private fun nodeFor(name: String): FixtureNode {
        val case = fixture.getValue("fold").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == name }
        val status = case.getValue("status").jsonObject
        val presence = case.getValue("holder_presence") as? JsonObject
        // A fixture time is relative: the offline case is shown two hours after the holder left.
        val lastSeen = presence?.let { Clock.System.now() - 2.hours }?.toEpochMilliseconds()?.toULong()
        return FixtureNode(
            self = self,
            holder = holder,
            status = ReplicationStatus(
                agentId = OpenAgent,
                holder = holder,
                state = status.getValue("state").jsonPrimitive.content,
                epoch = 1u,
                localTipSeq = 10u,
                behind = status.getValue("behind").jsonPrimitive.long.toULong(),
            ),
            holderOnline = presence?.getValue("online")?.jsonPrimitive?.content?.toBoolean() ?: true,
            lastSeenMs = lastSeen ?: 1uL,
        )
    }

    private fun window(width: Dp, node: CoreNodeHandle?, block: ComposeUiTest.(ShellLayoutConfigStore) -> Unit) =
        runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
            val store = ShellLayoutConfigStore(InMemorySecureSettingsStore(), "shell.replication.lanes")
            store.commit(ShellLayoutConfig.Default)
            val source = node?.let { flowOf<CoreNodeHandle?>(it).agentReplicationSource() }
            // The panel is hidden at intermediate widths; exercise its drawer presentation there.
            val drawer = ShellLayoutReducer.defaultCollapsedForWidth(width.value)
            val host = shellHost(drawer)
            setContent {
                val input = if (width < LettaDimens.Pane.wideBreakpoint) LettaHost(input = LettaInput.Touch) else LettaHost.Pointer
                ProvideLettaHost(input) {
                    SharedMaterialTheme(darkTheme = true) {
                        CompositionLocalProvider(
                            LocalAgentReplicationSource provides source,
                            LocalShellMembers provides MutableStateFlow(SettingsSectionModel("members", "Devices", emptyList())),
                        ) {
                            val layout = ShellWorkspaceLayout(
                                lanes = store.config.collectAsState().value,
                                lanesStore = store,
                                forceCompact = drawer,
                            )
                            LettaShellWorkspace(state(layout), host, Modifier.size(width, WindowHeight))
                        }
                    }
                }
            }
            waitForIdle()
            block(store)
        }

    private fun ComposeUiTest.chips() = onAllNodes(
        hasTestTag(ShellReplicationTags.CHIP),
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    private fun ComposeUiTest.awaitChip() = waitUntil(timeoutMillis = 10_000) { chips().isNotEmpty() }

    private fun ComposeUiTest.assertReads(text: String) {
        awaitChip()
        onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag(ShellReplicationTags.CHIP)), useUnmergedTree = true)
            .fetchSemanticsNodes().let { assertTrue(it.isNotEmpty(), "a chip reads \"$text\"") }
    }

    @Test
    fun aCurrentReplicaNamesTheHolderAndSaysItIsUpToDate() = window(1200.dp, nodeFor("a replica that is current")) {
        assertReads("Runs on server · Up to date")
    }

    @Test
    fun aReplicaBehindSaysByHowMuch() = window(1200.dp, nodeFor("a replica behind by three")) {
        assertReads("Runs on server · 3 behind")
    }

    @Test
    fun anOfflineHolderSaysWhenItWasLastSeen() = window(1200.dp, nodeFor("the holder went offline")) {
        assertReads("Runs on server · Last seen 2h ago")
    }

    @Test
    fun theChipStaysInsideTheWindowOnOneLineAtEveryWidth() = Widths.forEach { width ->
        window(width, nodeFor("a replica behind by three")) {
            awaitChip()
            val window = DpRect(0.dp, 0.dp, width, WindowHeight)
            chips().forEach { node ->
                val bounds = node.boundsInRoot.toDp(this)
                val inside = bounds.left >= window.left - Slack && bounds.right <= window.right + Slack
                assertTrue(inside, "the chip $bounds leaves the window at $width")
                assertTrue(bounds.bottom - bounds.top <= LettaDimens.Control.minTouchTarget, "the chip stays one line at $width")
            }
        }
    }

    @Test
    fun aWideWindowsTapShowsTheMembersViewBesideThePage() = window(1200.dp, nodeFor("a replica that is current")) { store ->
        awaitChip()
        val members = ModuleSlot(ShellViews.MEMBERS)
        assertTrue(members !in store.config.value.sideLane(), "nothing is shown until the person taps")
        onAllNodesWithTag(ShellReplicationTags.CHIP, useUnmergedTree = true)[0].performClick()
        waitUntil(timeoutMillis = 10_000) { members in store.config.value.sideLane() }
        onAllNodesWithTag(ShellReplicationTags.CHIP, useUnmergedTree = true)[0].performClick()
        waitForIdle()
        assertTrue(members in store.config.value.sideLane(), "a second tap keeps it shown; the view's own close hides it")
    }

    @Test
    fun aPhoneShowsTheStateWithoutATap() = window(360.dp, nodeFor("a replica that is current")) {
        awaitChip()
        chips().forEach { node -> assertNull(node.config.getOrNull(SemanticsActions.OnClick), "a phone cannot show the members view") }
    }

    @Test
    fun theAgentPanelDrawsTheChipUnderTheAgentsName() = window(1200.dp, nodeFor("a replica that is current")) {
        awaitChip()
        val panel = onNodeWithTag(ShellAgentPanelTags.PANEL).getUnclippedBoundsInRoot()
        val inPanel = chips().map { it.boundsInRoot.toDp(this) }.filter { it.left >= panel.left - Slack && it.right <= panel.right + Slack }
        assertNotNull(inPanel.firstOrNull(), "the panel draws the chip")
    }

    @Test
    fun aHostWithoutACoreNodeShowsNothing() = window(1200.dp, node = null) {
        waitForIdle()
        assertEquals(0, chips().size)
    }

    private fun state(layout: ShellWorkspaceLayout) = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(title = "Window title"),
        navigation = ShellWorkspaceNavigation(
            rail = ShellLibraryRailState(agents = listOf(OpenAgent to "Ada"), focus = ShellRailFocus(selectedAgentId = OpenAgent)),
            panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = OpenAgent)),
        ),
        layout = layout,
    )

    private fun shellHost(compact: Boolean) = LettaShellWorkspaceHost(
        actions = ShellWorkspaceNavigationActions(),
        slots = LettaShellWorkspaceSlots(
            main = { modifier -> Box(modifier.testTag(PageTag)) },
            agentCard = {},
            sidePane = {},
            overlays = {},
        ),
        chrome = ShellWindowChrome.Inline,
        drawer = ShellWorkspaceDrawer().apply { open = compact },
        events = ShellWorkspaceEvents(),
    )

    /** A core node whose streams hold one fixture case: this node and the holder as members, the holder's presence, the status. */
    private class FixtureNode(
        private val self: String,
        private val holder: String,
        private val status: ReplicationStatus,
        private val holderOnline: Boolean,
        private val lastSeenMs: ULong,
    ) : CoreNodeHandle by unused() {
        override suspend fun address() = PeerAddress(self, emptyList(), null)

        override fun membershipViews(): Flow<MembershipView> = flowOf(
            MembershipView(
                "home", null, false, emptyList(),
                listOf(
                    Member(self, MemberStatus.ACTIVE, null, "phone", listOf("node.replicate")),
                    Member(holder, MemberStatus.ACTIVE, null, "server", listOf("node.replicate", "node.execute")),
                ),
            ),
        )

        override fun presenceViews(): Flow<List<PeerPresence>> = flowOf(listOf(PeerPresence(holder, holderOnline, lastSeenMs)))

        override fun heldAgentViews(): Flow<List<CatalogHolding>> = flowOf(emptyList())

        override fun replication(agent: AgentId): Flow<ReplicationStatus?> = flowOf(status.takeIf { agent.value == it.agentId })
    }

    private companion object {
        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}

private fun Rect.toDp(test: ComposeUiTest): DpRect = with(test.density) { DpRect(left.toDp(), top.toDp(), right.toDp(), bottom.toDp()) }
