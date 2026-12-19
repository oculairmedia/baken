@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.node.diagnostics.CoreDiagnostics
import ca.oculair.baken.data.node.diagnostics.CoreDiagnosticsSource
import ca.oculair.baken.data.node.diagnostics.CoreMemberDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test

class CoreNodeDiagnosticsTest {
    @Test
    fun sectionFollowsTheOptionalCoreNodeBinding() = runComposeUiTest {
        val binding = MutableStateFlow<CoreDiagnosticsSource?>(null)
        setContent {
            Frame {
                rememberCoreNodeDiagnostics(binding)?.let { SettingsContributionSection(it) }
            }
        }

        val section = onNodeWithTag(SettingsSectionTags.SECTION_PREFIX + "core-node")
        section.assertDoesNotExist()
        runOnIdle { binding.value = diagnostics }
        section.assertExists()
        onNodeWithText("Node ID").assertExists()
        onNodeWithText("local-node").assertExists()
        onNodeWithText("constellation-id").assertExists()
        onNodeWithText("Desktop (active)").assertExists()
        runOnIdle { binding.value = null }
        section.assertDoesNotExist()
    }

    private val diagnostics = CoreDiagnosticsSource {
        CoreDiagnostics(
            "local-node",
            "constellation-id",
            listOf(CoreMemberDiagnostics("member-1", "Desktop", "ACTIVE")),
        )
    }
}
