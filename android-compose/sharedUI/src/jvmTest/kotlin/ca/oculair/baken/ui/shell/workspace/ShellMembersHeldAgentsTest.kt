@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationInvite
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationMembersSection
import ca.oculair.baken.data.node.membership.ConstellationMembership
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.HeldAgent
import ca.oculair.baken.data.node.membership.MemberPresence
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.membership.MemberRowKeys as Keys
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.settings.SETTINGS_CHIPS_MORE_SUFFIX
import ca.oculair.baken.ui.settings.SettingsSectionTags
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val Studio = CoreNodeId("a".repeat(64))
private val Laptop = CoreNodeId("b".repeat(64))
private val Height = 1000.dp
private val TouchBelow = 760.dp
private const val Timeout = 10_000L

/**
 * held-agents-v1 HA-12 in the shell's members module: each device lists the agents it holds (a count,
 * then names as tonal chips, past three behind "+N more"), every chip stays inside the module at a
 * phone's, a narrow and a wide tablet's and a desktop's width, a chip opens its agent, and moving
 * an agent between the two devices moves its chip.
 */
class ShellMembersHeldAgentsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val core = TwoNodes()
    private val section = ConstellationMembersSection(core, scope)
    private val opened = mutableListOf<String>()

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun module(width: Dp, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width.value.toInt(), height = Height.value.toInt()) {
            setContent {
                val host = if (width < TouchBelow) LettaHost(input = LettaInput.Touch) else LettaHost.Pointer
                ProvideLettaHost(host) {
                    SharedMaterialTheme(darkTheme = true) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            CompositionLocalProvider(LocalShellMembers provides section.model) {
                                ShellMembersModule(Modifier.size(width, Height), onOpenAgent = { opened += it })
                            }
                        }
                    }
                }
            }
            waitForIdle()
            block()
        }

    private fun ComposeUiTest.bounds(node: SemanticsMatcher): DpRect =
        onNode(node, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun ComposeUiTest.exists(node: SemanticsMatcher) =
        onAllNodes(node, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun held(member: CoreNodeId) = hasTestTag(SettingsSectionTags.ROW_PREFIX + Keys.HELD + member.hex)

    private fun chip(member: CoreNodeId, agent: String) =
        hasTestTag(SettingsSectionTags.OPTION_PREFIX + Keys.HELD_AGENT + member.hex + "-" + agent)

    private fun more(member: CoreNodeId) =
        hasTestTag(SettingsSectionTags.ROW_PREFIX + Keys.HELD + member.hex + SETTINGS_CHIPS_MORE_SUFFIX)

    private fun fitsAt(width: Dp) = module(width) {
        val module = bounds(hasTestTag(SHELL_MEMBERS_MODULE_TAG))
        val visible = listOf(chip(Studio, "agent-ada"), chip(Studio, "agent-bea"), chip(Studio, "agent-cy"), more(Studio))
        (visible + chip(Laptop, "agent-dee")).forEach { node ->
            onNode(node, useUnmergedTree = true).performScrollTo()
            val inner = bounds(node)
            val inside = inner.left >= module.left - Slack && inner.right <= module.right + Slack
            assertTrue(inside, "${node.description} $inner leaves $module at $width")
        }
        assertTrue(!exists(chip(Studio, "agent-eve")), "the fourth agent folds behind +2 more at $width")
        onNode(more(Studio), useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = Timeout) { exists(chip(Studio, "agent-fay")) }
        val last = bounds(chip(Studio, "agent-fay"))
        assertTrue(last.right <= module.right + Slack, "the unfolded chips wrap inside the module at $width")
    }

    @Test
    fun theHeldAgentsFitTheModuleOnAPhone() = fitsAt(360.dp)

    @Test
    fun theHeldAgentsFitTheModuleJustBelowTheWideBreakpoint() = fitsAt(700.dp)

    @Test
    fun theHeldAgentsFitTheModuleAtTheWideBreakpoint() = fitsAt(760.dp)

    @Test
    fun theHeldAgentsFitTheModuleOnADesktop() = fitsAt(1200.dp)

    @Test
    fun eachDeviceShowsHowManyAgentsItHoldsAndAChipOpensOne() = module(1200.dp) {
        onNode(held(Studio), useUnmergedTree = true).assertExists()
        onNode(androidx.compose.ui.test.hasText("Holds 5 agents"), useUnmergedTree = true).assertExists()
        onNode(androidx.compose.ui.test.hasText("Holds 1 agent"), useUnmergedTree = true).assertExists()
        onNode(chip(Laptop, "agent-dee"), useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(listOf("agent-dee"), opened)
    }

    @Test
    fun movingAnAgentToTheOtherDeviceMovesItsChip() = module(1200.dp) {
        onNode(chip(Studio, "agent-bea"), useUnmergedTree = true).assertExists()
        core.move("agent-bea", to = Laptop)
        waitUntil(timeoutMillis = Timeout) { exists(chip(Laptop, "agent-bea")) }
        assertTrue(!exists(chip(Studio, "agent-bea")), "the agent left the studio's row")
        onNode(androidx.compose.ui.test.hasText("Holds 2 agents"), useUnmergedTree = true).assertExists()
    }

    /** Two devices and the agents each holds, as the core's views would deliver them. */
    private class TwoNodes : ConstellationMembership {
        private val agents = mutableMapOf(
            "agent-ada" to Studio,
            "agent-bea" to Studio,
            "agent-cy" to Studio,
            "agent-eve" to Studio,
            "agent-fay" to Studio,
            "agent-dee" to Laptop,
        )
        private val names = mapOf(
            "agent-ada" to "Ada",
            "agent-bea" to "Bea",
            "agent-cy" to "Cy",
            "agent-dee" to "Dee",
            "agent-eve" to "Eve",
            "agent-fay" to "Fay",
        )
        private val view = MutableStateFlow(build())

        override val roster = view

        fun move(agent: String, to: CoreNodeId) {
            agents[agent] = to
            view.value = build()
        }

        private fun build() = ConstellationRoster(
            "c0ffee",
            Studio,
            listOf(member(Studio, "studio", setOf("admin.full")), member(Laptop, "laptop", setOf("store", "node.execute"))),
        )

        private fun member(id: CoreNodeId, name: String, capabilities: Set<String>) = ConstellationMember(
            id,
            name,
            MemberState.ACTIVE,
            capabilities,
            MemberPresence.Online,
            held = agents.filterValues { it == id }.keys.map { HeldAgent(it, names.getValue(it)) }.sortedBy { it.name },
        )

        override suspend fun invite() =
            Result.success(ConstellationInvite(Studio, "baken-peer:v1:${Studio.hex}@192.0.2.10:41641", "c0ffee"))

        override fun readJoiner(text: String): CoreNodeId? = null

        override suspend fun admit(joiner: CoreNodeId, name: String?, role: MemberRole) = Result.success(Unit)

        override suspend fun revoke(member: CoreNodeId) = Result.success(Unit)
    }

    private companion object {
        val Slack = 1.dp
    }
}
