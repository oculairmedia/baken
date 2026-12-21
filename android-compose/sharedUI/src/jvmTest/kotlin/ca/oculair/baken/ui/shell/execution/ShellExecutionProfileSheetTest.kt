@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.execution

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerActions
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.node.control.ExecutionPickerFactory
import ca.oculair.baken.data.node.control.MISSING_PROFILES_CODE
import ca.oculair.baken.data.node.control.MoveTargets
import ca.oculair.baken.data.node.control.TargetCheck
import ca.oculair.baken.data.node.control.profile.AgentProfileActions
import ca.oculair.baken.data.node.control.profile.AgentProfileContext
import ca.oculair.baken.data.node.control.profile.ModelProfileOption
import ca.oculair.baken.data.node.control.profile.ProfileSelection
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flowOf

private val LocalNode = CoreNodeId("a".repeat(64))
private val TargetNode = CoreNodeId("b".repeat(64))
private val Agent = AgentId("agent-a")
private val WindowHeight = 900.dp
private val Widths = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
private val Slack = 1.dp

/**
 * Per-agent "Use a profile for this agent" UX: shown only on `missing_profiles` refusal rows, opens the
 * profile pick/create sheet with the raw handle preserved until confirmation, triggers `applyProfile` then `moveNow`
 * on confirm, and fits cleanly inside the window at 360/700/760/1200 dp.
 */
class ShellExecutionProfileSheetTest {
    private class Harness(
        private val refusalCode: String = MISSING_PROFILES_CODE,
        override val canCreate: Boolean = true,
        private val verified: Boolean = false,
    ) :
        ExecutionPickerActions, AgentProfileActions {
        val applied = mutableListOf<ProfileSelection>()
        val moved = mutableListOf<CoreNodeId>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        val picker = ExecutionPicker(
            agent = Agent,
            input = flowOf(
                ExecutionPickerInput(
                    agent = Agent,
                    roster = ConstellationRoster(
                        "c0ffee",
                        LocalNode,
                        listOf(
                            ConstellationMember(LocalNode, "linux-host", MemberState.ACTIVE, setOf("node.execute", "store")),
                            ConstellationMember(TargetNode, "windows-desktop", MemberState.ACTIVE, setOf("node.execute", "store")),
                        ),
                    ),
                    placement = AgentPlacement(Agent, LocalNode.hex, 1, LocalNode.hex, "active", null),
                    moveTargets = MoveTargets(
                        epochN = 1,
                        epochClaimant = LocalNode.hex,
                        heads = emptySet(),
                        online = mapOf(TargetNode to true),
                        checks = mapOf(TargetNode to TargetCheck(refusalCode)),
                    ),
                    canMove = true,
                ),
            ),
            actions = this,
            scope = scope,
        )

        override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId) = Result.success(Unit)
        override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> {
            moved += target
            return Result.success(Unit)
        }

        override suspend fun loadContext(agent: AgentId, target: CoreNodeId) = Result.success(
            AgentProfileContext(
                agent = agent,
                currentHandle = "anthropic/claude-sonnet-4-5",
                profiles = listOf(
                    ModelProfileOption(
                        "main", "Main", "anthropic/claude-sonnet-4-5".takeIf { canCreate },
                        configuredOnTarget = true, boundOnHost = verified,
                    ),
                    ModelProfileOption("fast", "Fast", null, configuredOnTarget = false, boundOnHost = verified),
                ),
            ),
        )

        override suspend fun applyProfile(agent: AgentId, selection: ProfileSelection): Result<String> {
            applied += selection
            return Result.success("profile/main")
        }
    }

    private fun mount(width: Dp, harness: Harness, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
            setContent {
                SharedMaterialTheme(darkTheme = true) {
                    CompositionLocalProvider(
                        LocalShellExecution provides harness.picker,
                        LocalAgentProfileActions provides harness,
                    ) {
                        ShellExecutionModule(Modifier.size(width, WindowHeight))
                    }
                }
            }
            waitForIdle()
            block()
        }

    @Test
    fun onlyVerifiedHostsShowBoundAndNeitherHostPreselectsAProfile() {
        for (verified in listOf(false, true)) {
            mount(760.dp, Harness(canCreate = false, verified = verified)) {
                onNodeWithTag(ExecutionPickerTags.useProfile(TargetNode), useUnmergedTree = true).performClick()
                waitForIdle()
                val expected = if (verified) "Bound on paired host" else "Binding unknown"
                onNodeWithTag(UseProfileSheetTags.CONFIRM).assertIsNotEnabled()
                assertEquals(2, onAllNodesWithText(expected, useUnmergedTree = true).fetchSemanticsNodes().size)
            }
        }
    }

    @Test
    fun pairedPickerProvidesExistingProfilesOnlyAndRequiresAChoice() = runDesktopComposeUiTest(width = 760, height = 900) {
        val harness = Harness(canCreate = false)
        val source = ExecutionPickerSource(flowOf(ExecutionPickerFactory { _, _ -> harness.picker }))
        setContent {
            SharedMaterialTheme(darkTheme = true) {
                CompositionLocalProvider(LocalExecutionPickers provides source) {
                    ProvideShellExecution(Agent, store = null, compact = false) {
                        ShellExecutionModule(Modifier.size(760.dp, WindowHeight))
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithTag(ExecutionPickerTags.useProfile(TargetNode), useUnmergedTree = true).performClick()
        waitForIdle()
        assertTrue(onAllNodesWithTag(UseProfileSheetTags.CREATE_TOGGLE).fetchSemanticsNodes().isEmpty())
        onNodeWithTag(UseProfileSheetTags.CONFIRM).assertIsNotEnabled()
        onNodeWithTag(UseProfileSheetTags.PROFILE_PREFIX + "main").performClick()
        onNodeWithTag(UseProfileSheetTags.CONFIRM).performClick()
        waitForIdle()
        assertEquals(listOf<ProfileSelection>(ProfileSelection.Existing("main")), harness.applied)
        assertEquals(listOf(TargetNode), harness.moved)
    }

    @Test
    fun refusalActionAndProfileSheetFitWithinEveryWidth() = Widths.forEach { width ->
        val harness = Harness()
        mount(width, harness) {
            val actionTag = ExecutionPickerTags.useProfile(TargetNode)
            val buttonBounds = onNodeWithTag(actionTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(buttonBounds.left >= -Slack && buttonBounds.right <= width + Slack, "button leaves $width: $buttonBounds")

            onNodeWithTag(actionTag, useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag(UseProfileSheetTags.SHEET, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            val sheetBounds = onNodeWithTag(UseProfileSheetTags.SHEET, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(sheetBounds.left >= -Slack && sheetBounds.right <= width + Slack, "sheet leaves $width: $sheetBounds")
        }
    }

    @Test
    fun otherRefusalDoesNotOfferUseProfileAction() {
        val harness = Harness(refusalCode = "runtime_parity")
        mount(700.dp, harness) {
            val nodes = onAllNodesWithTag(ExecutionPickerTags.useProfile(TargetNode), useUnmergedTree = true).fetchSemanticsNodes()
            assertTrue(nodes.isEmpty(), "non-missing_profiles refusal must not offer Use a profile")
        }
    }

    private fun verifyConfirmFlow(expected: ProfileSelection, chooseInSheet: ComposeUiTest.() -> Unit) {
        val harness = Harness()
        mount(760.dp, harness) {
            onNodeWithTag(ExecutionPickerTags.useProfile(TargetNode), useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag(UseProfileSheetTags.CURRENT_HANDLE, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("anthropic/claude-sonnet-4-5", useUnmergedTree = true).assertExists()
            chooseInSheet()
            onNodeWithTag(UseProfileSheetTags.CONFIRM, useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 10_000) { harness.moved.isNotEmpty() }

            assertEquals(listOf(expected), harness.applied)
            assertEquals(listOf(TargetNode), harness.moved)
        }
    }

    @Test
    fun pickingExistingProfileConfirmsAndStartsMove() = verifyConfirmFlow(ProfileSelection.Existing("main")) {
        onNodeWithTag(UseProfileSheetTags.PROFILE_PREFIX + "main", useUnmergedTree = true).performClick()
    }

    @Test
    fun creatingProfileConfirmsAndStartsMove() = verifyConfirmFlow(
        ProfileSelection.Create("work", "work", "anthropic/claude-sonnet-4-5"),
    ) {
        onNodeWithTag(UseProfileSheetTags.CREATE_TOGGLE, useUnmergedTree = true).performClick()
        onNodeWithTag(UseProfileSheetTags.CREATE_ID, useUnmergedTree = true).performTextInput("work")
    }

    @Test
    fun cancelLeavesRawHandleUntouchedAndNeverMoves() {
        val harness = Harness()
        mount(760.dp, harness) {
            onNodeWithTag(ExecutionPickerTags.useProfile(TargetNode), useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag(UseProfileSheetTags.CANCEL, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag(UseProfileSheetTags.CANCEL, useUnmergedTree = true).performClick()
            waitForIdle()
            assertTrue(harness.applied.isEmpty(), "cancel must not call applyProfile")
            assertTrue(harness.moved.isEmpty(), "cancel must not start move")
        }
    }
}
