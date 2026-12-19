@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.pages.memory

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.memory.memfs.MemfsLoad
import ca.oculair.baken.data.memory.memfs.MemfsPageActions
import ca.oculair.baken.data.memory.memfs.MemfsPageState
import ca.oculair.baken.ui.components.LETTA_PAGE_TITLE_TAG
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.memory.MEMORY_AGENT_PICKER_TAG
import ca.oculair.baken.ui.memory.MEMORY_CONTEXT_BAR_TAG
import ca.oculair.baken.ui.memory.MemoryGraphRenderTest
import ca.oculair.baken.ui.memory.MemoryPageOptions
import ca.oculair.baken.ui.shell.pages.memfs.MemfsPageOptions
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The Memory destination's header at a phone (360dp), either side of the 720dp breakpoint (700dp,
 * 760dp) and a wide desktop (1200dp): the shell picks the agent, so the page draws no picker and the
 * Blocks | Files switch is the first row under the title; the counts are said once, by the legend
 * chips. The context bar shares the controls row when it fits and wraps below on a phone.
 */
class MemoryScopeGeometryTest {
    private val graph = MemoryGraphRenderTest()

    @Test
    fun theMemoryPageDrawsNoAgentPickerAtEveryWidth() = WIDTHS.forEach { width ->
        showBlocks(width) {
            onNodeWithTag(MEMORY_AGENT_PICKER_TAG).assertDoesNotExist()
            onAllNodesWithContentDescription("Choose agent").assertCountEquals(0)
            val titleBottom = onNodeWithTag(LETTA_PAGE_TITLE_TAG).getBoundsInRoot().bottom
            val switchTop = switchBounds().top
            assertTrue(
                switchTop >= titleBottom && switchTop - titleBottom < LettaDimens.Control.minTouchTarget,
                "at ${width}dp the Blocks | Files switch is the first row under the title (gap ${switchTop - titleBottom})",
            )
        }
    }

    @Test
    fun theCountsAreSaidOnceByTheLegendChipsAtEveryWidth() = WIDTHS.forEach { width ->
        showBlocks(width) {
            STATS_LABELS.forEach { label -> onAllNodesWithText(label).assertCountEquals(0) }
            LEGEND_CHIPS.forEach { chip -> onNodeWithText(chip).assertExists() }
        }
    }

    @Test
    fun theContextBarWrapsOnlyWhenItCannotFitBesideTheControls() = WIDTHS.forEach { width ->
        showBlocks(width) {
            val switch = switchBounds()
            val context = onNodeWithTag(MEMORY_CONTEXT_BAR_TAG).getBoundsInRoot()
            val chipsTop = onNodeWithText(LEGEND_CHIPS.first()).getBoundsInRoot().top
            if (width == 360) {
                assertTrue(context.top >= switch.bottom && context.top - switch.bottom <= LettaDimens.Space.sm + EPSILON)
            } else {
                val search = onNodeWithText("Search").getBoundsInRoot()
                assertTrue(context.left >= search.right, "at ${width}dp context must clear the Search action")
                assertTrue(context.top < switch.bottom && context.bottom > switch.top, "at ${width}dp share the controls row")
            }
            assertTrue(context.right <= width.dp && context.right > context.left)
            assertTrue(chipsTop >= switch.bottom)
            assertTrue(chipsTop >= context.bottom, "at ${width}dp the legend chips sit below the context bar")
        }
    }

    private fun ComposeUiTest.switchBounds() = onNodeWithTag(MemoryWorkspaceTags.view(MemoryWorkspaceView.Blocks)).getBoundsInRoot()

    private fun showBlocks(width: Int, check: ComposeUiTest.() -> Unit) = runDesktopComposeUiTest(width = width, height = HEIGHT) {
        val touch = width <= BELOW
        val binding = MemoryWorkspaceBinding(
            memory = graph.pageState(MemoryGraphRenderTest.HUMAN_BLOCK).copy(selection = null),
            memoryActions = graph.actions(),
            files = MemfsPageState(agentId = "agent-1", load = MemfsLoad.Loaded),
            filesActions = inert(),
            onFilesAgentChange = {},
            view = MemoryWorkspaceView.Blocks,
            onViewChange = {},
            memoryOptions = MemoryPageOptions(reducedMotion = true),
            filesOptions = MemfsPageOptions(touch = touch),
        )
        setContent {
            SharedMaterialTheme(darkTheme = true) {
                ProvideLettaHost(if (touch) LettaHost.Touch else LettaHost.Pointer) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { MemoryWorkspacePage(binding) }
                }
            }
        }
        mainClock.advanceTimeBy(MemoryGraphRenderTest.BLOOM_SETTLE_MILLIS)
        waitForIdle()
        check()
    }

    private fun inert(): MemfsPageActions =
        Proxy.newProxyInstance(MemfsPageActions::class.java.classLoader, arrayOf(MemfsPageActions::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MemfsPageActions"
                else -> null
            }
        } as MemfsPageActions

    private companion object {
        const val BELOW = 700
        const val HEIGHT = 820
        val WIDTHS = listOf(360, 535, BELOW, 760, 1200)
        val EPSILON = 1.dp

        /** The deleted stats row's labels ("0 Skills 3 Blocks 2 Schedules 1 Channels"). */
        val STATS_LABELS = listOf("Skills", "Schedules", "Channels")

        /** The legend chips, which keep the counts and stay the kind filters. */
        val LEGEND_CHIPS = listOf("Agent 1", "Memory 3", "Schedule 2", "Channel 1")
    }
}
