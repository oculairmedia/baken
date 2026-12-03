@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.composer

import com.letta.mobile.data.model.process.ProcessId
import com.letta.mobile.ui.chat.session.ChatActions
import com.letta.mobile.ui.chat.session.ChatComposerUiState
import com.letta.mobile.ui.chat.surface.RecordingChatActions
import kotlinx.collections.immutable.toImmutableList

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.transport.appserver.AppServerBackgroundProcess
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.surface.setPointerContent
import kotlin.test.Test
import kotlin.test.assertEquals

class BackgroundProcessShelfUiTest {
    @Test
    fun confirmedStopKeepsTheRowUntilTheHostRemovesIt() = runComposeUiTest {
        val snapshots = mutableStateOf(listOf(
            AppServerBackgroundProcess("p", type = "monitor", description = "worker"),
            AppServerBackgroundProcess("q", type = "agent_task", description = "reflection"),
        ))
        val stops = mutableListOf<String>()
        val actions = object : ChatActions by RecordingChatActions() {
            override fun stopBackgroundProcess(processId: ProcessId) { stops += processId.value }
        }
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(
                    composer = ChatComposerUiState(backgroundProcesses = snapshots.value.toImmutableList()),
                    actions = actions,
                ))
            }
        }
        onNodeWithText("Background processes", substring = true).assertDoesNotExist()
        onNodeWithTag("process_item_p").assertExists()
        onNodeWithTag("process_item_q").assertExists()
        onNodeWithContentDescription("Stop process p").performClick()
        runOnIdle { assertEquals(emptyList(), stops) }
        onNodeWithText("Stop background process?").assertExists()
        onNodeWithText("Stop", useUnmergedTree = true).performClick()
        runOnIdle { assertEquals(listOf("p"), stops) }
        onNodeWithTag("process_item_p").assertExists()
        runOnIdle { snapshots.value = emptyList() }
        onNodeWithTag("background_process_shelf").assertDoesNotExist()
    }

    @Test
    fun aChipWithoutAnOpenerIsNotClickableAndNeverStopsFromItsBody() = runComposeUiTest {
        // A host with no subagent opener: every chip body must be inert. Clicking a process chip
        // used to ask to stop it — a mis-tap on the body could kill a run the close button was meant for.
        val snapshots = mutableStateOf(listOf(
            AppServerBackgroundProcess("m", type = "monitor", description = "watcher"),
            AppServerBackgroundProcess("t", type = "agent_task", description = "audit"),
        ))
        val stops = mutableListOf<String>()
        val actions = object : ChatActions by RecordingChatActions() {
            override fun stopBackgroundProcess(processId: ProcessId) { stops += processId.value }
        }
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(
                    composer = ChatComposerUiState(backgroundProcesses = snapshots.value.toImmutableList()),
                    actions = actions,
                ))
            }
        }
        onNodeWithTag("process_item_m").assertHasNoClickAction()
        onNodeWithTag("process_item_t").assertHasNoClickAction()
        // The trailing close button is still the one way to stop, confirm and all.
        onNodeWithContentDescription("Stop process m").performClick()
        onNodeWithText("Stop background process?").assertExists()
        onNodeWithText("Stop", useUnmergedTree = true).performClick()
        runOnIdle { assertEquals(listOf("m"), stops) }
    }

    @Test
    fun anAgentTaskChipBodyOpensItsSubagentAndNeverStops() = runComposeUiTest {
        val snapshots = mutableStateOf(listOf(
            AppServerBackgroundProcess("t", type = "agent_task", description = "audit"),
        ))
        val stops = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val actions = object : ChatActions by RecordingChatActions() {
            override fun stopBackgroundProcess(processId: ProcessId) { stops += processId.value }
        }
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(
                    composer = ChatComposerUiState(backgroundProcesses = snapshots.value.toImmutableList()),
                    actions = actions,
                    host = ChatSurfaceHost(openSubagent = { call, _, _ -> opened += call }),
                ))
            }
        }
        onNodeWithTag("process_item_t").performClick()
        runOnIdle {
            assertEquals(listOf("t"), opened)
            assertEquals(emptyList(), stops)
        }
    }
}
