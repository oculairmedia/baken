@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.QrModules
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.pairing.AgentChoice
import ca.oculair.baken.ui.pairing.InstallAndPairBindings
import ca.oculair.baken.ui.pairing.PairingTags
import ca.oculair.baken.ui.shell.modules.ShellModuleTags
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * "Pair a device" is a shell module: the shared inviter over the host's pairing bindings, drawn at whatever size its
 * place gives it. At every checked width it spans its place, and the access form, its button and the linked devices
 * stay inside it; a host that cannot pair devices shows the unavailable module; a wide window draws it in the side
 * lane beside the page.
 */
class ShellPairingModuleTest {
    private val calls = mutableListOf<String>()

    /** The host's `pair.*` methods: one linked device, no pending invite. */
    private val rpc = AdminRpcInvoker { method, _ ->
        calls += method
        when (method) {
            "pair.peer.list" -> buildJsonArray { add(device()) }
            "pair.invite.list" -> JsonArray(emptyList())
            else -> error("the module did not ask for $method")
        }
    }

    private fun device(): JsonElement = buildJsonObject {
        put("nodeId", PHONE)
        put("name", "Test phone")
        put("pairedAtMs", 1)
        put("capabilities", buildJsonArray { add("chat.read") })
    }

    private fun bindings(rpc: AdminRpcInvoker?) = InstallAndPairBindings(
        joinFlow = { error("the pairing module never joins a host") },
        qrEncoder = QrEncoder { QrModules(QR_SIZE) { row, col -> (row + col) % 2 == 0 } },
        rpc = rpc,
        agents = listOf(AgentChoice("agent-desk", "Desk")),
        onOpenChat = {},
        nowMs = { 0L },
    )

    private fun hostForWidth(width: Dp) = if (width < TOUCH_BELOW) LettaHost.Touch else LettaHost.Pointer

    private fun inABox(
        width: Dp,
        bindings: InstallAndPairBindings?,
        host: LettaHost = hostForWidth(width),
        block: ComposeUiTest.() -> Unit,
    ) =
        runDesktopComposeUiTest(width = width.value.toInt(), height = HEIGHT.value.toInt()) {
            setContent {
                ProvideLettaHost(host) {
                    ProvideShellPairing(bindings) {
                        Box(Modifier.size(width, HEIGHT).testTag(PLACE)) { ShellPairingModule(Modifier.fillMaxSize()) }
                    }
                }
            }
            waitUntil(timeoutMillis = TIMEOUT_MS) { exists(PairingTags.deviceRow(PHONE)) || exists(ShellModuleTags.UNAVAILABLE) }
            block()
        }

    private fun ComposeUiTest.exists(tag: String) = onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun DpRect.contains(inner: DpRect) =
        inner.left >= left - EDGE && inner.right <= right + EDGE && inner.top >= top - EDGE

    private fun spansItsPlaceWithEverythingInside(
        width: Dp,
        host: LettaHost = hostForWidth(width),
    ) = inABox(width, bindings(rpc), host) {
        val place = bounds(PLACE)
        val module = bounds(PairingTags.SHELL_MODULE)
        val spanned = (module.right - module.left).value
        assertEquals(width.value, spanned, absoluteTolerance = 1f, message = "the module spans its place at $width")
        assertTrue(place.contains(module), "the module stays in its place at $width: $module in $place")
        for (tag in listOf(PairingTags.INVITE_SHOW, PairingTags.agentOption("agent-desk"), PairingTags.deviceRow(PHONE))) {
            val inner = bounds(tag)
            assertTrue(module.contains(inner), "$tag stays inside the module at $width: $inner in $module")
            assertTrue(inner.right - inner.left > 0.dp, "$tag is drawn at $width")
        }
        assertTrue("pair.peer.list" in calls, "the module reads the linked devices from the host: $calls")
    }

    @Test
    fun onAPhoneTheModuleSpansItsPlace() = spansItsPlaceWithEverythingInside(360.dp)

    @Test
    fun justBelowTheWideBreakpointTheModuleSpansItsPlace() = spansItsPlaceWithEverythingInside(700.dp)

    @Test
    fun justAboveTheWideBreakpointTheModuleSpansItsPlace() = spansItsPlaceWithEverythingInside(760.dp)

    @Test
    fun onADesktopTheModuleSpansItsPlace() = spansItsPlaceWithEverythingInside(1200.dp)

    @Test
    fun compactTabletUsesTheTouchPairingPanel() = spansItsPlaceWithEverythingInside(700.dp, LettaHost.Touch)

    @Test
    fun expandedTabletUsesTheTouchPairingPanel() = spansItsPlaceWithEverythingInside(760.dp, LettaHost.Touch)

    @Test
    fun landscapeTabletUsesTheTouchPairingPanel() = spansItsPlaceWithEverythingInside(1200.dp, LettaHost.Touch)

    @Test
    fun aWaitingEndpointShowsItsIdentityAndCannotIssueAnInvite() {
        val host = AdminRpcInvoker { method, _ ->
            when (method) {
                "pair.peer.list" -> buildJsonObject {
                    put("peers", buildJsonArray { add(device()) })
                    put("node_id", HOST)
                    put("route", "waiting")
                }
                "pair.invite.list" -> JsonArray(emptyList())
                else -> error("unexpected request $method")
            }
        }
        inABox(360.dp, bindings(host)) {
            onNodeWithText("Waiting for a connection", substring = true).assertExists()
            onNodeWithText(HOST, substring = true).assertExists()
            onNodeWithTag(PairingTags.INVITE_SHOW).assertIsNotEnabled()
        }
    }

    @Test
    fun aHostThatCannotPairShowsTheModuleAsUnavailable() {
        inABox(1200.dp, bindings = null) {
            assertTrue(exists(ShellModuleTags.UNAVAILABLE))
            assertTrue(!exists(PairingTags.SHELL_MODULE))
        }
        inABox(360.dp, bindings(rpc = null)) {
            assertTrue(exists(ShellModuleTags.UNAVAILABLE), "bindings that reach no node cannot pair either")
        }
        assertEquals(emptyList(), calls)
    }

    private fun besideThePage(width: Dp) = runDesktopComposeUiTest(width = width.value.toInt(), height = HEIGHT.value.toInt()) {
        val lanes = ShellLayoutConfig(
            version = ShellLayoutConfig.VERSION,
            lanes = mapOf(
                ShellLanes.MAIN to listOf(ModuleSlot(ShellViews.PAGE)),
                ShellLanes.SIDE to listOf(ModuleSlot(ShellViews.PAIRING)),
            ),
        )
        val host = LettaShellWorkspaceHost(
            actions = ShellWorkspaceNavigationActions(),
            slots = LettaShellWorkspaceSlots(
                main = { modifier -> Box(modifier.testTag(PAGE)) },
                agentCard = {},
                sidePane = {},
                overlays = {},
            ),
            chrome = ShellWindowChrome.Hoisted {},
            drawer = ShellWorkspaceDrawer(),
            events = ShellWorkspaceEvents(),
        )
        val state = LettaShellWorkspaceState(
            header = ShellWorkspaceHeaderState(title = "Window title"),
            navigation = ShellWorkspaceNavigation(
                rail = ShellLibraryRailState(
                    agents = listOf("agent-desk" to "Desk"),
                    focus = ShellRailFocus(selectedAgentId = "agent-desk"),
                ),
                panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Desk", agentId = "agent-desk")),
            ),
            layout = ShellWorkspaceLayout(lanes = lanes),
        )
        setContent {
            ProvideLettaHost(LettaHost.Pointer) {
                ProvideShellPairing(bindings(rpc)) { LettaShellWorkspace(state, host, Modifier.size(width, HEIGHT)) }
            }
        }
        waitUntil(timeoutMillis = TIMEOUT_MS) { exists(PairingTags.deviceRow(PHONE)) }
        val page = bounds(PAGE)
        val module = bounds(PairingTags.SHELL_MODULE)
        assertTrue(module.left >= page.right - EDGE, "the module sits after the page at $width: $module, page $page")
        assertTrue(module.right <= width + EDGE, "the module stays in the window at $width: $module")
        assertTrue(module.contains(bounds(PairingTags.INVITE_SHOW)), "the invite button stays inside the module at $width")
    }

    @Test
    fun aDesktopWindowDrawsTheModuleBesideThePage() = besideThePage(1200.dp)

    @Test
    fun justAboveTheWideBreakpointTheModuleIsBesideThePage() = besideThePage(760.dp)

    private companion object {
        const val PLACE = "pairing-module-place"
        const val PAGE = "pairing-module-page"
        const val HOST = "c0dec0dec0dec0dec0dec0dec0dec0dec0dec0dec0dec0dec0dec0dec0dec0de"
        const val PHONE = "ab12cd34ab12cd34ab12cd34ab12cd34ab12cd34ab12cd34ab12cd34ab12cd34"
        const val QR_SIZE = 21
        const val TIMEOUT_MS = 10_000L
        val HEIGHT = 900.dp
        val TOUCH_BELOW = 600.dp
        val EDGE = 1.dp
    }
}
