@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import kotlinx.collections.immutable.toImmutableList

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toAwtImage
import java.io.File
import javax.imageio.ImageIO
import ca.oculair.baken.data.transport.appserver.AppServerBackgroundProcess
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.SubagentEntry
import ca.oculair.baken.data.model.SubagentActivitySnapshot
import ca.oculair.baken.ui.chat.subagents.ProvideComposerSubagents
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.setPointerContent
import kotlin.test.Test
import kotlin.test.assertEquals

class BackgroundProcessShelfUiTest {
    @Test
    fun twoLongTasksStaySingleLineAndOpenTheirOwnDetails() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val entries = listOf(
            SubagentEntry("first", "Review the very long first running task description for a narrow phone", status = "running",
                subagentAgentId = "parent", activity = SubagentActivitySnapshot(lines = listOf("secret tool command")), totalTokens = 1000),
            SubagentEntry("second", "Review the very long second running task description for a narrow phone", status = "running",
                parentAgentId = "parent", activity = SubagentActivitySnapshot(lines = listOf("another tool command"))),
        )
        setPointerContent {
            MaterialTheme {
                ProvideComposerSubagents(ConversationId("conversation"), entries, { id, _, _ -> opened += id }) {
                    BackgroundProcessShelf(emptyList(), {}, Modifier.width(280.dp))
                }
            }
        }
        val toggle = onNodeWithText("2 tasks running")
        toggle.performClick()
        val first = onNodeWithTag("composer_task_first")
        val second = onNodeWithTag("composer_task_second")
        val firstBounds = first.getUnclippedBoundsInRoot()
        val secondBounds = second.getUnclippedBoundsInRoot()
        onNodeWithText("secret tool command", substring = true).assertDoesNotExist()
        onNodeWithText("another tool command", substring = true).assertDoesNotExist()
        kotlin.test.assertEquals(firstBounds.left, secondBounds.left, "nested tasks must not indent in the shelf")
        kotlin.test.assertTrue(firstBounds.bottom - firstBounds.top <= 48.dp, "first task must fit one compact row: $firstBounds")
        kotlin.test.assertTrue(secondBounds.bottom - secondBounds.top <= 48.dp, "second task must fit one compact row: $secondBounds")
        kotlin.test.assertTrue(secondBounds.top >= firstBounds.bottom)
        ImageIO.write(onNodeWithTag("background_process_shelf").captureToImage().toAwtImage(), "png", File("/tmp/pr2902-single-line.png"))
        onNodeWithText(entries[1].description).performClick()
        runOnIdle { assertEquals(listOf("second"), opened) }
        toggle.performClick()
        first.assertDoesNotExist()
        second.assertDoesNotExist()
    }
    @Test
    fun mixedInventoryDeduplicatesAgentTaskAndOpensExactDispatch() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val stops = mutableListOf<String>()
        val processes = mutableStateOf(listOf(AppServerBackgroundProcess("task", "agent_task")))
        val entries = mutableStateOf(listOf(SubagentEntry("call", "Review change", status = "running", taskId = "task")))
        setPointerContent {
            MaterialTheme {
                ProvideComposerSubagents(ConversationId("conversation"), entries.value, { call, _, _ -> opened += call }) {
                    ChatComposerPanel(ComposerInputs(
                        actions = RecordingChatActions(),
                        composer = ChatComposerUiState(
                            backgroundProcesses = processes.value.toImmutableList(),
                            stopScopedBackgroundProcess = { stops += it },
                        ),
                        host = ChatSurfaceHost(openSubagent = { call, _, _ -> opened += call }),
                    ))
                }
            }
        }
        onNodeWithText("1 task running").performClick()
        onNodeWithText("Review change").performClick()
        runOnIdle { assertEquals(listOf("call"), opened) }
        onNodeWithContentDescription("Stop process task").performClick()
        onNodeWithText("Stop", useUnmergedTree = true).performClick()
        runOnIdle {
            assertEquals(listOf("task"), stops)
            assertEquals(listOf("call"), opened)
            processes.value = emptyList()
        }
        onNodeWithText("1 task running").assertExists()
        onNodeWithContentDescription("Stop process task").assertDoesNotExist()
        runOnIdle { entries.value = entries.value.map { it.copy(status = "completed") } }
        onNodeWithText("1 task running").assertDoesNotExist()
    }

    @Test
    fun confirmedStopKeepsTheRowUntilTheHostRemovesIt() = runComposeUiTest {
        val snapshots = mutableStateOf(listOf(
            AppServerBackgroundProcess("p", type = "monitor", description = "worker"),
            AppServerBackgroundProcess("q", type = "agent_task", description = "reflection"),
        ))
        val stops = mutableListOf<String>()
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(
                    actions = RecordingChatActions(),
                    composer = ChatComposerUiState(
                        backgroundProcesses = snapshots.value.toImmutableList(),
                        stopScopedBackgroundProcess = { stops += it },
                    ),
                ))
            }
        }
        onNodeWithTag("process_item_p").assertDoesNotExist()
        onNodeWithText("1 task running · 1 watching").performClick()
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
    fun watchesShowAStillEyeAndAreNotCountedAsRunning() = runComposeUiTest {
        val rows = mutableStateOf(listOf(
            AppServerBackgroundProcess("m", type = "monitor", description = "checks on the pull request"),
            AppServerBackgroundProcess("n", type = "monitor", description = "deploy log"),
        ))
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(
                    actions = RecordingChatActions(),
                    composer = ChatComposerUiState(backgroundProcesses = rows.value.toImmutableList()),
                ))
            }
        }
        onNodeWithTag("running_tasks_eye", useUnmergedTree = true).assertExists()
        onNodeWithText("2 watching").performClick()
        onAllNodesWithContentDescription("Monitor watching", useUnmergedTree = true).assertCountEquals(2)
        onNodeWithContentDescription("Monitor running", useUnmergedTree = true).assertDoesNotExist()
        runOnIdle { rows.value = listOf(AppServerBackgroundProcess("b", type = "bash", description = "build")) }
        onNodeWithText("1 task running").assertExists()
        onNodeWithTag("running_tasks_eye", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithContentDescription("Bash running", useUnmergedTree = true).assertExists()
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
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(
                    actions = RecordingChatActions(),
                    composer = ChatComposerUiState(
                        backgroundProcesses = snapshots.value.toImmutableList(),
                        stopScopedBackgroundProcess = { stops += it },
                    ),
                ))
            }
        }
        onNodeWithText("1 task running · 1 watching").performClick()
        onNodeWithTag("process_item_m").assertHasNoClickAction()
        onNodeWithTag("process_item_t").assertHasNoClickAction()
        // The trailing close button is still the one way to stop, confirm and all.
        onNodeWithContentDescription("Stop process m").performClick()
        onNodeWithText("Stop background process?").assertExists()
        onNodeWithText("Stop", useUnmergedTree = true).performClick()
        runOnIdle { assertEquals(listOf("m"), stops) }
    }

    @Test
    fun bashWithoutScopedControlHasNoStopAndPreservesDraftFocus() = runComposeUiTest {
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(actions = RecordingChatActions(), composer = ChatComposerUiState(
                    text = "draft",
                    backgroundProcesses = listOf(AppServerBackgroundProcess("b", "bash", "sleep 3\nsecond line")).toImmutableList(),
                )))
            }
        }
        val draft = onNodeWithTag(ComposerTestTags.INPUT)
        draft.requestFocus().assertIsFocused()
        val toggle = onNodeWithText("1 task running")
        toggle.performTouchInput { click() }
        draft.assertIsFocused().assertTextEquals("draft")
        onNodeWithText("sleep 3").assertExists()
        onNodeWithContentDescription("Stop process b").assertDoesNotExist()
        toggle.performTouchInput { click() }
        draft.assertIsFocused().assertTextEquals("draft")
        onNodeWithText("sleep 3").assertDoesNotExist()
    }

    @Test
    fun anAgentTaskChipBodyOpensItsSubagentAndNeverStops() = runComposeUiTest {
        val snapshots = mutableStateOf(listOf(
            AppServerBackgroundProcess("t", type = "agent_task", description = "audit"),
        ))
        val stops = mutableListOf<String>()
        val opened = mutableListOf<String>()
        setPointerContent {
            MaterialTheme {
                ChatComposerPanel(ComposerInputs(
                    actions = RecordingChatActions(),
                    composer = ChatComposerUiState(
                        backgroundProcesses = snapshots.value.toImmutableList(),
                        stopScopedBackgroundProcess = { stops += it },
                    ),
                    host = ChatSurfaceHost(openSubagent = { call, _, _ -> opened += call }),
                ))
            }
        }
        onNodeWithText("1 task running").performClick()
        onNodeWithTag("process_item_t").performClick()
        runOnIdle {
            assertEquals(listOf("t"), opened)
            assertEquals(emptyList(), stops)
        }
    }
}
