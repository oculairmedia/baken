@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.data.node.membership.MemberPresence
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.membership.MemberRowKeys as Keys
import ca.oculair.baken.data.node.membership.MemberState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.node.membership.ConstellationInvite
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationMembersSection
import ca.oculair.baken.data.node.membership.ConstellationMembership
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.settings.SettingsSectionModel
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaPaneTags
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.settings.BackendSettingsActions
import ca.oculair.baken.ui.settings.SettingsPage
import ca.oculair.baken.ui.settings.SettingsPageServices
import ca.oculair.baken.ui.settings.SettingsPageState
import ca.oculair.baken.ui.settings.SettingsSectionTags
import ca.oculair.baken.ui.shell.modules.ShellModuleTags
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val Admin = CoreNodeId("a".repeat(64))
private val Laptop = CoreNodeId("b".repeat(64))
private val Joiner = CoreNodeId("c".repeat(64))
private val Kiosk = CoreNodeId("d".repeat(64))
private val Now = kotlin.time.Instant.fromEpochMilliseconds(1_800_000_000_000)
private const val Page = "members-module-page"
private const val TimeoutMillis = 10_000L
private val WindowHeight = 1000.dp
private val TouchBelow = 760.dp
private val Widths = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
private val PageSlot = ModuleSlot(ShellViews.PAGE)
private val MembersSlot = ModuleSlot(ShellViews.MEMBERS)

/**
 * The join flow is one section drawn in two places: Settings, and the shell's members module, which
 * a layout may place in either lane. At every checked width the roster, the invite (its address
 * line and a square code no wider than the QR token) and the admit form stay inside the module; an
 * admin admits a device and revokes it, and the revoked device is marked and no longer offered.
 */
class ShellMembersModuleTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val core = RosterCore()
    private val section = ConstellationMembersSection(core, scope) { Now }

    @AfterTest
    fun tearDown() = scope.cancel()

    @Composable
    private fun Frame(width: Dp, content: @Composable () -> Unit) {
        val host = if (width < TouchBelow) LettaHost(input = LettaInput.Touch) else LettaHost.Pointer
        ProvideLettaHost(host) {
            SharedMaterialTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
    }

    private fun module(width: Dp, members: StateFlow<SettingsSectionModel>?, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
            setContent {
                Frame(width) {
                    CompositionLocalProvider(LocalShellMembers provides members) {
                        ShellMembersModule(Modifier.size(width, WindowHeight))
                    }
                }
            }
            waitForIdle()
            block()
        }

    private fun ComposeUiTest.bounds(node: SemanticsMatcher): DpRect = onNode(node, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun ComposeUiTest.exists(node: SemanticsMatcher) = onAllNodes(node, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** The section's row keyed [key]. */
    private fun row(key: String) = hasTestTag(SettingsSectionTags.ROW_PREFIX + key)

    private fun ComposeUiTest.assertInside(outer: DpRect, node: SemanticsMatcher, width: Dp) {
        val inner = bounds(node)
        val inside = inner.left >= outer.left - Slack && inner.right <= outer.right + Slack
        assertTrue(inside, "${node.description} $inner leaves $outer at $width")
    }

    private fun fitsAt(width: Dp) = module(width, section.model) {
        onNode(row(Keys.INVITE)).performScrollTo().performClick()
        waitUntil(timeoutMillis = TimeoutMillis) { exists(row(Keys.INVITE_QR)) }

        val module = bounds(hasTestTag(SHELL_MEMBERS_MODULE_TAG))
        assertEquals(width.value, module.width.value, absoluteTolerance = 1f, message = "the module takes its slot at $width")
        val card = bounds(Card)
        assertTrue(card.left >= module.left && card.right <= module.right, "the section stays in the module at $width")
        listOf(
            row(Keys.MEMBER + Admin.hex),
            row(Keys.MEMBER + Laptop.hex),
            row(Keys.REVOKE + Laptop.hex),
            row(Keys.INVITE_ADDRESS),
            row(Keys.INVITE_NODE),
            row(Keys.JOINER),
            AdmitAction,
        ).forEach { assertInside(card, it, width) }

        val code = onNodeWithContentDescription("Code with this device's address").performScrollTo().getUnclippedBoundsInRoot()
        assertEquals(code.width.value, code.height.value, absoluteTolerance = 1f, message = "the code is square at $width")
        assertTrue(code.width <= LettaDimens.Pane.qrCodeMaxWidth + Slack, "the code is at most the QR width at $width")
        assertTrue(code.left >= card.left && code.right <= card.right, "the code stays in the section at $width")
    }

    @Test
    fun theRosterInviteAndAdmitFitTheModuleOnAPhone() = fitsAt(360.dp)

    @Test
    fun theRosterInviteAndAdmitFitTheModuleJustBelowTheWideBreakpoint() = fitsAt(700.dp)

    @Test
    fun theRosterInviteAndAdmitFitTheModuleAtTheWideBreakpoint() = fitsAt(760.dp)

    @Test
    fun theRosterInviteAndAdmitFitTheModuleOnADesktop() = fitsAt(1200.dp)

    @Test
    fun anAdminAdmitsADeviceAndRevokesIt() = module(1200.dp, section.model) {
        onNode(row(Keys.JOINER)).performScrollTo().performTextInput(Joiner.hex)
        onNode(AdmitAction).performScrollTo().performClick()
        waitUntil(timeoutMillis = TimeoutMillis) { exists(row(Keys.REVOKE + Joiner.hex)) }
        assertEquals(listOf(Joiner), core.admitted)

        onNode(row(Keys.REVOKE + Joiner.hex)).performScrollTo().performClick()
        onNode(hasText("Revoke") and hasAnyAncestor(hasTestTag(LettaPaneTags.CONFIRM)), useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = TimeoutMillis) { !exists(row(Keys.REVOKE + Joiner.hex)) }
        assertEquals(listOf(Joiner), core.revoked)
        val joinerRow = hasAnyAncestor(row(Keys.MEMBER + Joiner.hex))
        onNode(hasText("Revoked") and joinerRow, useUnmergedTree = true).assertExists()
    }

    /** presence-v1 PR-10: each member row in the module reads its presence after its role. */
    @Test
    fun eachMemberRowShowsItsPresence() = module(1200.dp, section.model) {
        mapOf(
            Admin to "Admin · Online",
            Laptop to "Runs agents · Last seen 2h ago",
            Kiosk to "Read-only · Not seen since this device started",
        ).forEach { (id, text) ->
            onNode(hasText(text) and hasAnyAncestor(row(Keys.MEMBER + id.hex)), useUnmergedTree = true).assertExists()
        }
    }

    @Test
    fun aHostWithoutACoreNodeShowsTheModuleAsUnavailable() = module(1200.dp, members = null) {
        onNodeWithTag(ShellModuleTags.UNAVAILABLE).assertExists()
        onNodeWithTag(SHELL_MEMBERS_MODULE_TAG).assertDoesNotExist()
    }

    /** The side lane docks beside the page in wide windows and stays out of a phone's drawer. */
    @Test
    fun aLayoutPlacesTheModuleBesideThePageInAWideWindowAndAPhoneLeavesItToSettings() = Widths.forEach { width ->
        assertPlacement(width, inSideLane = true, visible = width >= TouchBelow)
    }

    /** At 760 dp the rail leaves less than two 380 dp slots in the main lane. The page has priority. */
    @Test
    fun mainLaneKeepsThePageAndAddsMembersWhenBothSlotsFit() = Widths.forEach { width ->
        assertPlacement(width, inSideLane = false, visible = width == 1200.dp)
    }

    private fun assertPlacement(width: Dp, inSideLane: Boolean, visible: Boolean) {
        runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
            setContent {
                Frame(width) {
                    CompositionLocalProvider(LocalShellMembers provides section.model) {
                        LettaShellWorkspace(workspace(inSideLane), shellHost(), Modifier.size(width = width, height = WindowHeight))
                    }
                }
            }
            waitForIdle()
            if (!visible) {
                onNodeWithTag(Page, useUnmergedTree = true).assertExists()
                onNodeWithTag(SHELL_MEMBERS_MODULE_TAG).assertDoesNotExist()
            } else {
                val page = bounds(hasTestTag(Page))
                val module = bounds(hasTestTag(SHELL_MEMBERS_MODULE_TAG))
                assertTrue(module.left >= page.right - Slack, "the module follows the page at $width")
                assertTrue(module.right <= width + Slack, "the module ends inside the window at $width")
                assertTrue(module.height >= WindowHeight / 2, "the module takes the lane's height at $width")
            }
        }
    }

    /** Settings draws the same section, with the roster from the core's view, at a phone's and a desktop's width. */
    @Test
    fun settingsShowsTheRosterAtPhoneAndDesktopWidths() = listOf(360.dp, 1200.dp).forEach { width ->
        runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
            setContent {
                Frame(width) {
                    val config = LettaConfig(id = "default", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "ws://host.invalid:4500")
                    val services = SettingsPageServices(
                        BackendSettingsActions(onConfigSaved = {}),
                        contributions = listOf(section.contribution),
                    )
                    SettingsPage(SettingsPageState(config), services)
                }
            }
            waitUntil(timeoutMillis = TimeoutMillis) { exists(Card) }
            onNode(row(Keys.MEMBER + Laptop.hex)).performScrollTo().assertExists()
            val bounds = bounds(Card)
            assertTrue(bounds.left >= 0.dp && bounds.right <= width + Slack, "the section fits the page at $width")
        }
    }

    private fun workspace(inSideLane: Boolean) = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(title = "Window title"),
        navigation = ShellWorkspaceNavigation(
            rail = ShellLibraryRailState(agents = listOf("agent-a" to "Ada"), focus = ShellRailFocus(selectedAgentId = "agent-a")),
            panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = "agent-a")),
        ),
        layout = ShellWorkspaceLayout(
            lanes = ShellLayoutConfig(
                version = ShellLayoutConfig.VERSION,
                lanes = if (inSideLane) {
                    mapOf(ShellLanes.MAIN to listOf(PageSlot), ShellLanes.SIDE to listOf(MembersSlot))
                } else {
                    mapOf(ShellLanes.MAIN to listOf(PageSlot, MembersSlot))
                },
            ),
        ),
    )

    private fun shellHost() = LettaShellWorkspaceHost(
        actions = ShellWorkspaceNavigationActions(),
        slots = LettaShellWorkspaceSlots(
            main = { modifier -> Box(modifier.testTag(Page)) },
            agentCard = {},
            sidePane = {},
            overlays = {},
        ),
        chrome = ShellWindowChrome.Hoisted {},
        drawer = ShellWorkspaceDrawer(),
        events = ShellWorkspaceEvents(),
    )

    /** An admin's core: admitting adds an active member and revoking marks it revoked, as the core's view would. */
    private class RosterCore : ConstellationMembership {
        private val view = MutableStateFlow(
            ConstellationRoster(
                "c0ffee",
                Admin,
                listOf(
                    ConstellationMember(Admin, "studio", MemberState.ACTIVE, setOf("admin.full"), MemberPresence.Online),
                    ConstellationMember(
                        Laptop,
                        "laptop",
                        MemberState.ACTIVE,
                        setOf("store", "node.execute"),
                        MemberPresence.LastSeen(Now - kotlin.time.Duration.parse("2h")),
                    ),
                    ConstellationMember(Kiosk, "kiosk", MemberState.ACTIVE, setOf("ui")),
                ),
            ),
        )
        val admitted = mutableListOf<CoreNodeId>()
        val revoked = mutableListOf<CoreNodeId>()

        override val roster = view

        override suspend fun invite() =
            Result.success(ConstellationInvite(Admin, "baken-peer:v1:${Admin.hex}@192.0.2.10:41641", "c0ffee"))

        override fun readJoiner(text: String) = CoreNodeId(text.trim()).takeIf { it.hex.length == Admin.hex.length }

        override suspend fun admit(joiner: CoreNodeId, name: String?, role: MemberRole): Result<Unit> {
            admitted += joiner
            val added = ConstellationMember(joiner, name, MemberState.ACTIVE, setOf("store"))
            view.value = view.value.copy(members = view.value.members + added)
            return Result.success(Unit)
        }

        override suspend fun revoke(member: CoreNodeId): Result<Unit> {
            revoked += member
            val members = view.value.members.map {
                if (it.id == member) it.copy(state = MemberState.REVOKED, capabilities = emptySet()) else it
            }
            view.value = view.value.copy(members = members)
            return Result.success(Unit)
        }
    }

    private companion object {
        val Slack = 1.dp
        val Card = hasTestTag(SettingsSectionTags.SECTION_PREFIX + Keys.SECTION)
        val AdmitAction = hasTestTag(SettingsSectionTags.ACTION_PREFIX + Keys.ADMIT)
    }
}
