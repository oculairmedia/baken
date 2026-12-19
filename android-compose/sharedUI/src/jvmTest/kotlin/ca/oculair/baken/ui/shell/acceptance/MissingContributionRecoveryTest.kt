@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.acceptance

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutAgentPort
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutAuthor
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.canvas.boards.ProvideCanvasBoardSource
import ca.oculair.baken.ui.shell.modules.ShellModuleTags
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
import ca.oculair.baken.ui.shell.workspace.LocalShellLayoutAgentPort
import ca.oculair.baken.ui.shell.workspace.rememberShellLayoutController

import ca.oculair.baken.data.model.view.RuntimeViewId
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import kotlin.test.Test
import kotlin.test.assertEquals

class MissingContributionRecoveryTest {
    @Test
    fun unavailableContributionsLeaveThePageAndResetReachable() = runDesktopComposeUiTest(width = 1800, height = 800) {
        val fixture = AcceptanceWorkspace()
        val port = ShellLayoutAgentPort()
        val settings = InMemorySecureSettingsStore()
        val host = fixture.host()
        setContent {
            CompositionLocalProvider(LocalShellLayoutAgentPort provides port) {
                ProvideCanvasBoardSource(fixture.boards) {
                    val controller = rememberShellLayoutController(null, settings)
                    LettaShellWorkspace(fixture.state(controller.workspaceLayout().lanes), host, Modifier.size(1800.dp, 800.dp))
                }
            }
        }
        waitForIdle()
        val missing = fixture.lanes(main = listOf(fixture.page, ModuleSlot(RuntimeViewId("missing.contribution"))),
            side = listOf(ModuleSlot(ShellViews.CANVAS, "absent-board")))
        port.commit(ShellLayoutAuthor.Person, "Stored unavailable contributions", missing, port.attached.value!!.config.value)
        waitForIdle()
        assertEquals(2, onAllNodesWithTag(ShellModuleTags.UNAVAILABLE).fetchSemanticsNodes().size)
        onNodeWithTag(AcceptanceWorkspace.PAGE).assertExists()
        onNodeWithTag(AcceptanceWorkspace.RESET).performClick()
        waitForIdle()
        assertEquals(ShellLayoutConfig.Default, port.attached.value!!.config.value)
        assertEquals(0, onAllNodesWithTag(ShellModuleTags.UNAVAILABLE).fetchSemanticsNodes().size)
        onNodeWithTag(AcceptanceWorkspace.PAGE).assertExists()
    }

    @Test
    fun unknownSlotSurvivesSavingAndUpgrading() {
        val page = ModuleSlot(ShellViews.PAGE)
        val unknown = ModuleSlot(RuntimeViewId("missing.contribution"), "object")
        val saved = ShellLayoutConfig(version = 0, lanes = mapOf(ShellLanes.MAIN to listOf(page, unknown)))

        val restored = ShellLayoutConfig.decode(saved.encode()).upgraded()

        assertEquals(listOf(page, unknown), restored.mainLane())
    }
}
