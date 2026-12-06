@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.node.diagnostics.CoreDiagnostics
import com.letta.mobile.data.node.diagnostics.CoreDiagnosticsSource
import com.letta.mobile.data.node.diagnostics.CoreMemberDiagnostics
import kotlin.test.Test

class CoreNodeDiagnosticsTest {
    @Test
    fun sectionFollowsTheOptionalCoreNodeBinding() = runComposeUiTest {
        val binding = mutableStateOf<CoreDiagnosticsSource?>(null)
        setContent {
            Frame {
                rememberCoreNodeDiagnostics(binding.value)?.let { SettingsContributionSection(it) }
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
